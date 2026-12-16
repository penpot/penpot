use crate::error::{Error, Result};
use crate::shapes::Shape;
use crate::view::Viewbox;
use crate::{get_gpu_state, performance};

use skia_safe::{self as skia, IRect, Paint, RRect, Rect};

use super::{gpu_state::GpuState, tiles, tiles::Tile, tiles::TileRect, tiles::TileViewbox};
use crate::math::Point;

#[cfg(test)]
#[path = "surfaces_tests.rs"]
mod tests;

use base64::{engine::general_purpose, Engine as _};
use std::collections::{HashMap, HashSet};

const TEXTURES_CACHE_CAPACITY: usize = 1024;
const TEXTURES_BATCH_DELETE: usize = 256;

// This is the amount of extra space we're going to give to all the surfaces to render shapes.
// If it's too big it could affect performance.
const TILE_SIZE: i32 = tiles::TILE_SIZE as i32;
const TILE_SIZE_MULTIPLIER: i32 = 2;
const TILE_MARGIN_SIZE: i32 = TILE_SIZE * TILE_SIZE_MULTIPLIER / 4;
const TILE_DRAWABLE_RECT: IRect = IRect {
    left: TILE_MARGIN_SIZE,
    top: TILE_MARGIN_SIZE,
    right: TILE_MARGIN_SIZE + TILE_SIZE,
    bottom: TILE_MARGIN_SIZE + TILE_SIZE,
};
/// Doc atlas memory budget, in pixels. The same total memory as the old
/// 4096x4096 side cap, but spent where it matters: at dpr 2 the atlas keeps 2
/// device px per doc px for a viewport-sized window instead of resampling
/// every tile down to 1 px per doc px.
const DOC_ATLAS_MAX_PIXELS: f32 = 4096. * 4096.;

/// GPU→GPU copy of `src` from `from` into `dst`, replacing destination pixels,
/// including transparent pixels, within the current canvas clip.
fn draw_surface_src_rect_to_dst(
    from: &mut skia::Surface,
    to_canvas: &skia::Canvas,
    src: skia::Rect,
    dst: skia::Rect,
    sampling: skia::SamplingOptions,
) {
    if src.is_empty() || dst.is_empty() {
        return;
    }
    to_canvas.save();
    // Hard clip: AA softens shared tile edges so the backbuffer background
    // shows through as 1px seams when tiles are composed with SrcOver.
    to_canvas.clip_rect(dst, None, false);
    let sx = dst.width() / src.width();
    let sy = dst.height() / src.height();
    to_canvas.translate((dst.left, dst.top));
    to_canvas.scale((sx, sy));
    to_canvas.translate((-src.left, -src.top));
    let mut paint = skia::Paint::default();
    paint.set_blend_mode(skia::BlendMode::Src);
    from.draw(to_canvas, (0.0, 0.0), sampling, Some(&paint));
    to_canvas.restore();
}

/// Copy a rendered tile into an atlas slot. Packed slots keep a 1px border so
/// Linear filtering on compose does not sample the neighboring cell.
fn blit_drawable_into_tile_atlas_slot(
    current: &mut skia::Surface,
    atlas_canvas: &skia::Canvas,
    src: skia::Rect,
    slot: skia::Rect,
    slot_size: i32,
) {
    let nearest = skia::SamplingOptions::new(skia::FilterMode::Nearest, skia::MipmapMode::None);
    let content = tiles::tile_atlas_content_rect(slot, slot_size);
    if content == slot {
        draw_surface_src_rect_to_dst(current, atlas_canvas, src, slot, nearest);
        return;
    }

    let linear = skia::SamplingOptions::new(skia::FilterMode::Linear, skia::MipmapMode::None);
    draw_surface_src_rect_to_dst(current, atlas_canvas, src, content, linear);

    atlas_canvas.save();
    atlas_canvas.clip_rect(slot, None, false);
    atlas_canvas.clip_rect(content, Some(skia::ClipOp::Difference), false);
    draw_surface_src_rect_to_dst(current, atlas_canvas, src, slot, nearest);
    atlas_canvas.restore();
}

pub fn get_cache_size(viewbox: &Viewbox, interest: i32) -> skia::ISize {
    // First we retrieve the extended area of the viewport that we could render.
    let TileRect(isx, isy, iex, iey) =
        tiles::get_tiles_for_viewbox_with_interest(viewbox, interest);

    let dx = if isx.signum() != iex.signum() { 1 } else { 0 };
    let dy = if isy.signum() != iey.signum() { 1 } else { 0 };

    (
        ((iex - isx).abs() + dx) * TILE_SIZE,
        ((iey - isy).abs() + dy) * TILE_SIZE,
    )
        .into()
}

#[derive(Debug, PartialEq)]
pub enum DrawOnCache {
    Yes,
    No,
}

#[repr(u32)]
#[derive(Debug, PartialEq, Clone, Copy)]
#[allow(unused)]
pub enum SurfaceId {
    Target = 0b000_0000_0001,
    Filter = 0b000_0000_0010,
    Cache = 0b000_0000_0100,
    Current = 0b000_0000_1000,
    Fills = 0b000_0001_0000,
    Strokes = 0b000_0010_0000,
    DropShadows = 0b000_0100_0000,
    InnerShadows = 0b000_1000_0000,
    TextDropShadows = 0b001_0000_0000,
    Export = 0b010_0000_0000,
    UI = 0b100_0000_0000,
    Debug = 0b100_0000_0001,
    Atlas = 0b100_0000_0010,
    Backbuffer = 0b100_0000_0100,
    TileAtlas = 0b100_0000_1000,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub struct TileCacheKey {
    pub tile: Tile,
    pub scale_bits: u32,
}

impl TileCacheKey {
    pub fn new(tile: Tile, scale: f32) -> Self {
        Self {
            tile,
            scale_bits: scale.to_bits(),
        }
    }

    pub fn matches_scale(&self, scale: f32) -> bool {
        self.scale_bits == scale.to_bits()
    }

    pub fn scale(&self) -> f32 {
        f32::from_bits(self.scale_bits)
    }
}

/// True when the atlas window `[origin, origin + size/scale]` holds `doc_rect`.
fn doc_atlas_covers(
    origin: skia::Point,
    size: skia::ISize,
    scale: f32,
    doc_rect: skia::Rect,
) -> bool {
    if size.width <= 0 || size.height <= 0 {
        return false;
    }
    let scale = scale.max(0.01);
    doc_rect.left >= origin.x
        && doc_rect.top >= origin.y
        && doc_rect.right <= origin.x + (size.width as f32) / scale
        && doc_rect.bottom <= origin.y + (size.height as f32) / scale
}

/// Where the doc atlas sits and how dense it is.
///
/// `density` is the render density of the tiles written into it
/// (`Viewbox::get_scale()` == zoom * dpr). Storing the atlas at that density
/// keeps the composite a 1:1 copy. The old cap of 1.0 px per doc px resampled
/// every tile on HiDPI screens and at zoom > 100%, and `draw_atlas_to_backbuffer`
/// scaled it back up again - that is the soft look over the whole canvas.
///
/// A tile far outside the viewport does not stretch the window across the
/// document: that would spend the budget on empty space and downscale the part
/// the user looks at. The window follows the viewport and the tile is refused
/// by `doc_atlas_covers`, so it stays in the tile cache, where it is sharp.
fn doc_atlas_layout(
    doc_rect: skia::Rect,
    view_rect: skia::Rect,
    density: f32,
    max_side: f32,
) -> (skia::Point, skia::ISize, f32) {
    let density = density.max(0.01);
    let max_side = max_side.max(tiles::TILE_SIZE);

    let fit_scale = |w: f32, h: f32| -> f32 {
        (DOC_ATLAS_MAX_PIXELS / (w * h))
            .sqrt()
            .min(max_side / w)
            .min(max_side / h)
    };

    let union_w =
        (doc_rect.right.max(view_rect.right) - doc_rect.left.min(view_rect.left)).max(1.0);
    let union_h =
        (doc_rect.bottom.max(view_rect.bottom) - doc_rect.top.min(view_rect.top)).max(1.0);

    let (left_of, top_of, right_of, bottom_of) = if fit_scale(union_w, union_h) < density {
        (
            view_rect.left,
            view_rect.top,
            view_rect.right,
            view_rect.bottom,
        )
    } else {
        (
            doc_rect.left.min(view_rect.left),
            doc_rect.top.min(view_rect.top),
            doc_rect.right.max(view_rect.right),
            doc_rect.bottom.max(view_rect.bottom),
        )
    };

    let (mut left, mut top, mut right, mut bottom, mut scale) = (0.0, 0.0, 0.0, 0.0, 0.0);

    // Padding lowers the realloc frequency while panning, but the backdrop only
    // ever has to cover the viewport: a padded window that can no longer afford
    // the render density trades sharpness for a rarer realloc. Prefer density.
    for pad in [tiles::TILE_SIZE, 0.0] {
        let l = left_of.floor() - pad;
        let t = top_of.floor() - pad;
        let r = right_of.ceil() + pad;
        let b = bottom_of.ceil() + pad;

        let w = (r - l).max(1.0);
        let h = (b - t).max(1.0);
        let candidate = fit_scale(w, h).min(density).max(0.01);

        if candidate > scale {
            left = l;
            top = t;
            right = r;
            bottom = b;
            scale = candidate;
        }

        if scale >= density {
            break;
        }
    }

    let doc_w = (right - left).max(1.0);
    let doc_h = (bottom - top).max(1.0);

    let width = (doc_w * scale).ceil().clamp(1.0, max_side) as i32;
    let height = (doc_h * scale).ceil().clamp(1.0, max_side) as i32;

    (
        skia::Point::new(left, top),
        skia::ISize::new(width, height),
        scale,
    )
}

pub struct DocAtlas {
    // Document-space backdrop that gets incrementally updated as tiles render.
    // Its window follows the viewport (see doc_atlas_layout), not the union of
    // everything ever rendered.
    pub surface: skia::Surface,
    pub origin: skia::Point,
    pub size: skia::ISize,
    /// Atlas pixels per document pixel. It tracks the render density
    /// (`zoom * dpr`) so the composite stays a 1:1 copy, and drops to that
    /// value only when the pixel budget or the GPU side limit forces it.
    pub scale: f32,
    /// Optional document-space bounds (1 unit == 1 doc px @ 100% zoom) used to
    /// clamp atlas writes/clears so the atlas doesn't grow due to outlier tile rects.
    pub doc_bounds: Option<skia::Rect>,
    /// Last atlas write per (tile, scale). Scale is part of the key so zoom
    /// levels do not overwrite each other's placement metadata.
    pub tile_doc_rects: HashMap<TileCacheKey, skia::Rect>,
}

impl DocAtlas {
    pub fn try_new() -> Result<Self> {
        // Keep atlas as a regular surface like the rest. Start with a tiny
        // transparent surface and grow it on demand.
        let mut surface = get_gpu_state().create_surface_with_dimensions(1, 1)?;

        surface.canvas().clear(skia::Color::TRANSPARENT);

        Ok(Self {
            surface,
            origin: skia::Point::new(0.0, 0.0),
            size: skia::ISize::new(0, 0),
            scale: 1.0,
            doc_bounds: None,
            tile_doc_rects: HashMap::default(),
        })
    }

    // TODO: delete one docatlas is optional
    pub fn is_empty(&self) -> bool {
        self.size.width <= 0 || self.size.height <= 0
    }

    /// Drops all atlas content while keeping its allocation and placement.
    pub fn clear(&mut self) {
        self.surface.canvas().clear(skia::Color::TRANSPARENT);
        self.tile_doc_rects.clear();
    }

    /// Current atlas bounds in document space.
    fn doc_window_rect(&self) -> skia::Rect {
        let scale = self.scale.max(0.01);
        skia::Rect::from_ltrb(
            self.origin.x,
            self.origin.y,
            self.origin.x + (self.size.width as f32) / scale,
            self.origin.y + (self.size.height as f32) / scale,
        )
    }

    fn covers(&self, doc_rect: skia::Rect) -> bool {
        doc_atlas_covers(self.origin, self.size, self.scale, doc_rect)
    }

    /// Sets the document-space bounds used to clamp atlas updates.
    /// Pass `None` to disable clamping.
    pub fn set_doc_bounds(&mut self, bounds: Option<skia::Rect>) {
        self.doc_bounds = bounds.filter(|b| !b.is_empty());
    }

    fn clamp_doc_rect_to_bounds(&self, doc_rect: skia::Rect) -> skia::Rect {
        if doc_rect.is_empty() {
            return doc_rect;
        }
        if let Some(bounds) = self.doc_bounds {
            let mut r = doc_rect;
            if r.intersect(bounds) {
                r
            } else {
                skia::Rect::new_empty()
            }
        } else {
            doc_rect
        }
    }

    /// Resizes/re-anchors the atlas so it holds `doc_rect`.
    /// Returns whether the atlas covers that rect afterwards: a `false` means
    /// the rect lies outside the window the budget allows, and the caller must
    /// not write it (a partial copy would place it at wrong density).
    fn ensure_atlas_contains(
        &mut self,
        gpu_state: &mut GpuState,
        doc_rect: skia::Rect,
        density: f32,
        view_rect: skia::Rect,
    ) -> bool {
        if doc_rect.is_empty() || self.covers(doc_rect) {
            return self.covers(doc_rect);
        }

        // The doc atlas is a surface like the canvas, so the surface cap
        // applies here, not the tile texture cap: max_texture_size() is capped
        // at 4096, which drops the atlas below the render density for any
        // window wider than 2048 CSS px at dpr 2. DOC_ATLAS_MAX_PIXELS still
        // bounds the memory - the shape may be wide, the area may not grow.
        let max_side = gpu_state.max_surface_size() as f32;
        let (origin, size, new_scale) = doc_atlas_layout(doc_rect, view_rect, density, max_side);

        if !doc_atlas_covers(origin, size, new_scale, doc_rect) {
            return false;
        }

        let mut new_surface =
            match gpu_state.create_surface_with_dimensions(size.width, size.height) {
                Ok(surface) => surface,
                Err(_) => return false,
            };
        new_surface.canvas().clear(skia::Color::TRANSPARENT);

        // Carry the old content over only when that does not resample it. At a
        // higher density the old pixels are too coarse: dropping them costs one
        // re-render and stays sharp, copying them would keep the blur for the
        // rest of the session.
        let old_scale = self.scale.max(0.01);
        if !self.is_empty() && new_scale <= old_scale + f32::EPSILON {
            let scale_ratio = new_scale / old_scale;
            let dx = (self.origin.x - origin.x) * new_scale;
            let dy = (self.origin.y - origin.y) * new_scale;

            let image = self.surface.image_snapshot();
            let src =
                skia::Rect::from_xywh(0.0, 0.0, self.size.width as f32, self.size.height as f32);
            let dst = skia::Rect::from_xywh(
                dx,
                dy,
                (self.size.width as f32) * scale_ratio,
                (self.size.height as f32) * scale_ratio,
            );
            new_surface.canvas().draw_image_rect(
                &image,
                Some((&src, skia::canvas::SrcRectConstraint::Fast)),
                dst,
                &skia::Paint::default(),
            );
        }

        self.origin = origin;
        self.size = size;
        self.scale = new_scale;
        self.surface = new_surface;
        true
    }

    /// Blit a Current-surface drawable rect into the doc atlas without
    /// `image_snapshot` (GPU→GPU draw; avoids per-tile sync stalls).
    #[allow(clippy::too_many_arguments)]
    fn blit_current_drawable_into_atlas(
        &mut self,
        gpu_state: &mut GpuState,
        current: &mut skia::Surface,
        drawable_src: skia::Rect,
        tile_doc_rect: skia::Rect,
        sampling: skia::SamplingOptions,
        density: f32,
        view_doc: skia::Rect,
    ) -> Result<()> {
        if tile_doc_rect.is_empty() || drawable_src.is_empty() {
            return Ok(());
        }

        let mut clipped_doc_rect = tile_doc_rect;
        if let Some(bounds) = self.doc_bounds {
            if !clipped_doc_rect.intersect(bounds) {
                return Ok(());
            }
        }
        if clipped_doc_rect.is_empty() {
            return Ok(());
        }

        if !self.ensure_atlas_contains(gpu_state, clipped_doc_rect, density, view_doc) {
            return Ok(());
        }

        let dst = skia::Rect::from_xywh(
            (clipped_doc_rect.left - self.origin.x) * self.scale,
            (clipped_doc_rect.top - self.origin.y) * self.scale,
            clipped_doc_rect.width() * self.scale,
            clipped_doc_rect.height() * self.scale,
        );

        let tw = tile_doc_rect.width().max(1.0);
        let th = tile_doc_rect.height().max(1.0);
        let dw = drawable_src.width();
        let dh = drawable_src.height();
        let src = skia::Rect::from_xywh(
            drawable_src.left + ((clipped_doc_rect.left - tile_doc_rect.left) / tw) * dw,
            drawable_src.top + ((clipped_doc_rect.top - tile_doc_rect.top) / th) * dh,
            (clipped_doc_rect.width() / tw) * dw,
            (clipped_doc_rect.height() / th) * dh,
        );

        draw_surface_src_rect_to_dst(current, self.surface.canvas(), src, dst, sampling);
        Ok(())
    }

    /// Clears a doc-space rect from the atlas **without** growing it.
    ///
    /// Unlike [`clear_doc_rect_in_atlas`], this method clips `doc_rect` to the
    /// current atlas bounds and skips silently if there is no overlap. Use this
    /// when evicting stale shape content (e.g. before a drag re-render) where
    /// growing the atlas to accommodate an out-of-range rect would be wasteful.
    pub fn clear_doc_rect_in_atlas_clipped(&mut self, doc_rect: skia::Rect) {
        if self.is_empty() || doc_rect.is_empty() {
            return;
        }

        let scale = self.scale.max(0.01);
        let atlas_doc_right = self.origin.x + (self.size.width as f32) / scale;
        let atlas_doc_bottom = self.origin.y + (self.size.height as f32) / scale;

        // Intersect with current atlas bounds in doc space.
        let mut clipped = doc_rect;
        let atlas_bounds = skia::Rect::from_ltrb(
            self.origin.x,
            self.origin.y,
            atlas_doc_right,
            atlas_doc_bottom,
        );
        if !clipped.intersect(atlas_bounds) {
            return;
        }

        // Apply doc_bounds clamping.
        if let Some(bounds) = self.doc_bounds {
            if !clipped.intersect(bounds) {
                return;
            }
        }

        if clipped.is_empty() {
            return;
        }

        let dst = skia::Rect::from_xywh(
            (clipped.left - self.origin.x) * scale,
            (clipped.top - self.origin.y) * scale,
            clipped.width() * scale,
            clipped.height() * scale,
        );

        // Use Clear instead of clipping to avoid reading the destination.
        let mut paint = skia::Paint::default();
        paint.set_blend_mode(skia::BlendMode::Clear);
        paint.set_anti_alias(true);
        self.surface.canvas().draw_rect(dst, &paint);
    }

    pub fn clear_doc_rect_in_atlas(
        &mut self,
        gpu_state: &mut GpuState,
        doc_rect: skia::Rect,
    ) -> Result<()> {
        let doc_rect = self.clamp_doc_rect_to_bounds(doc_rect);
        if doc_rect.is_empty() {
            return Ok(());
        }

        let view_rect = self.doc_window_rect();
        if !self.ensure_atlas_contains(gpu_state, doc_rect, self.scale, view_rect) {
            return Ok(());
        }

        // Destination is document-space rect mapped into atlas pixel coords.
        let dst = skia::Rect::from_xywh(
            (doc_rect.left - self.origin.x) * self.scale,
            (doc_rect.top - self.origin.y) * self.scale,
            doc_rect.width() * self.scale,
            doc_rect.height() * self.scale,
        );

        // Use Clear instead of clipping to avoid reading the destination.
        let mut paint = skia::Paint::default();
        paint.set_blend_mode(skia::BlendMode::Clear);
        paint.set_anti_alias(true);
        self.surface.canvas().draw_rect(dst, &paint);
        Ok(())
    }

    /// Clears the last atlas region written by `key` (if any).
    ///
    /// This avoids clearing the entire logical tile rect which, at very low
    /// zoom levels, can be enormous in document space and would unnecessarily
    /// grow / rescale the atlas.
    pub fn clear_tile_in_atlas(
        &mut self,
        gpu_state: &mut GpuState,
        key: TileCacheKey,
    ) -> Result<()> {
        if let Some(doc_rect) = self.tile_doc_rects.remove(&key) {
            self.clear_doc_rect_in_atlas(gpu_state, doc_rect)?;
        }
        Ok(())
    }

    /// Returns a snapshot of the atlas together with its scale and origin, so the
    /// caller can take it **once** per `rebuild_backbuffer_crop_cachef` and share it
    /// across all shapes that need the tile/atlas fallback path — avoiding an
    /// `image_snapshot` (and potential GPU flush) per shape.
    pub fn snapshot_for_drag_crop(&mut self) -> Option<(skia::Image, f32, skia::Point)> {
        if self.is_empty() {
            return None;
        }
        Some((
            self.surface.image_snapshot(),
            self.scale.max(0.01),
            self.origin,
        ))
    }
}

pub struct Surfaces {
    // is the final destination surface, the one that it is represented in the canvas element.
    target: skia::Surface,
    filter: skia::Surface,
    cache: skia::Surface,
    // keeps the current render
    current: skia::Surface,
    // keeps the current shape's fills
    shape_fills: skia::Surface,
    // keeps the current shape's strokes
    shape_strokes: skia::Surface,
    // used for rendering shadows
    drop_shadows: skia::Surface,
    // used for rendering over shadows.
    inner_shadows: skia::Surface,
    // used for rendering text drop shadows
    text_drop_shadows: skia::Surface,
    // used for displaying auxiliary workspace elements
    ui: skia::Surface,
    // for drawing debug info.
    debug: skia::Surface,
    // for drawing tiles.
    export: skia::Surface,
    // Persistent viewport-sized surface used to keep the last presented frame.
    backbuffer: skia::Surface,
    // Atlas used to keep tiles.
    tile_atlas: skia::Surface,

    tiles: TileTextureCache,
    pub atlas: DocAtlas,
    sampling_options: skia::SamplingOptions,
    atlas_sampling_options: skia::SamplingOptions,
    pub margins: skia::ISize,
    // Tracks which surfaces have content (dirty flag bitmask)
    dirty_surfaces: u32,
    extra_tile_dims: skia::ISize,
    dpr: f32,
}

#[allow(dead_code)]
impl Surfaces {
    pub fn try_new(
        (width, height): (i32, i32),
        sampling_options: skia::SamplingOptions,
        tile_dims: skia::ISize,
    ) -> Result<Self> {
        let gpu_state = get_gpu_state();

        let extra_tile_dims = skia::ISize::new(
            tile_dims.width * TILE_SIZE_MULTIPLIER,
            tile_dims.height * TILE_SIZE_MULTIPLIER,
        );
        let margins = skia::ISize::new(extra_tile_dims.width / 4, extra_tile_dims.height / 4);

        let target = gpu_state.create_target_surface(width, height)?;
        let filter = gpu_state.create_surface_with_isize(extra_tile_dims)?;
        let cache = gpu_state.create_surface_with_dimensions(width, height)?;
        let backbuffer = gpu_state.create_surface_with_dimensions(width, height)?;

        let max_texture_size = gpu_state.max_texture_size();
        let tile_atlas =
            gpu_state.create_surface_with_dimensions(max_texture_size, max_texture_size)?;

        let current = gpu_state.create_surface_with_isize(extra_tile_dims)?;

        let drop_shadows = gpu_state.create_surface_with_isize(extra_tile_dims)?;
        let inner_shadows = gpu_state.create_surface_with_isize(extra_tile_dims)?;
        let text_drop_shadows = gpu_state.create_surface_with_isize(extra_tile_dims)?;
        let shape_fills = gpu_state.create_surface_with_isize(extra_tile_dims)?;
        let shape_strokes = gpu_state.create_surface_with_isize(extra_tile_dims)?;
        let export = gpu_state.create_surface_with_isize(extra_tile_dims)?;

        let ui = gpu_state.create_surface_with_dimensions(width, height)?;
        let debug = gpu_state.create_surface_with_dimensions(width, height)?;

        let tiles = TileTextureCache::new(tile_atlas.width(), tile_atlas.height());
        let atlas = DocAtlas::try_new()?;
        Ok(Self {
            target,
            filter,
            cache,
            current,
            drop_shadows,
            inner_shadows,
            text_drop_shadows,
            shape_fills,
            shape_strokes,
            ui,
            debug,
            export,
            backbuffer,
            tile_atlas,
            tiles,
            atlas,
            sampling_options,
            atlas_sampling_options: skia::SamplingOptions::new(
                skia::FilterMode::Nearest,
                skia::MipmapMode::None,
            ),
            margins,
            dirty_surfaces: 0,
            extra_tile_dims,
            dpr: 1.0,
        })
    }

    /// Pack `needed_slots` into the existing 4096 atlas by shrinking the
    /// physical cell size. No-op when the layout already fits.
    pub fn ensure_tile_atlas_layout(&mut self, needed_slots: usize) {
        let atlas_px = self.tile_atlas.width().min(self.tile_atlas.height());
        let slot = tiles::tile_atlas_slot_size(needed_slots, atlas_px);
        if slot == self.tiles.slot_size() {
            return;
        }
        self.tiles
            .repack(self.tile_atlas.width(), self.tile_atlas.height(), slot);
        self.tile_atlas.canvas().clear(skia::Color::TRANSPARENT);
    }

    pub fn set_dpr(&mut self, dpr: f32) {
        self.dpr = dpr;
    }

    pub fn clear_tiles(&mut self) {
        self.tiles.clear();
    }

    fn tile_atlas_sampling(&self) -> skia::SamplingOptions {
        if self.tiles.slot_size() < TILE_SIZE {
            skia::SamplingOptions::new(skia::FilterMode::Linear, skia::MipmapMode::None)
        } else {
            self.atlas_sampling_options
        }
    }

    pub fn draw_tile_atlas_to_backbuffer(
        &mut self,
        viewbox: &Viewbox,
        tile_viewbox: &TileViewbox,
        background: skia::Color,
    ) {
        self.tiles.update(viewbox, tile_viewbox);
        let sampling = self.tile_atlas_sampling();
        let canvas = self.backbuffer.canvas();
        canvas.clear(background);
        canvas.draw_atlas(
            &self.tile_atlas.image_snapshot(),
            &self.tiles.transforms,
            &self.tiles.textures,
            None,
            skia::BlendMode::SrcOver,
            sampling,
            None,
            None,
        );
    }

    /// Draw the persistent atlas onto the backbuffer using the current viewbox transform.
    /// Intended for fast pan/zoom-out previews (avoids per-tile composition).
    /// Clears Backbuffer to `background` first so atlas-uncovered regions don't
    /// show stale content when the atlas only partially covers the viewport.
    pub fn draw_atlas_to_backbuffer(&mut self, viewbox: Viewbox, background: skia::Color) {
        if self.atlas.is_empty() {
            return;
        }

        let canvas = self.backbuffer.canvas();
        canvas.save();
        canvas.reset_matrix();
        let size = canvas.base_layer_size();
        canvas.clip_rect(
            skia::Rect::from_xywh(0.0, 0.0, size.width as f32, size.height as f32),
            None,
            true,
        );
        canvas.clear(background);

        let s = viewbox.get_scale();
        let scale = self.atlas.scale.max(0.01);
        canvas.translate((
            (self.atlas.origin.x + viewbox.pan.x) * s,
            (self.atlas.origin.y + viewbox.pan.y) * s,
        ));
        canvas.scale((s / scale, s / scale));

        let sampling = skia::SamplingOptions::new(skia::FilterMode::Linear, skia::MipmapMode::None);
        self.atlas
            .surface
            .draw(canvas, (0.0, 0.0), sampling, Some(&skia::Paint::default()));

        canvas.restore();
    }

    /// Fast pan/zoom preview: draw the doc atlas as backdrop, then overlay HQ
    /// cached tile textures placed via their stored document rects (pan + scale).
    pub fn draw_combined_atlas_to_backbuffer(
        &mut self,
        viewbox: &Viewbox,
        tile_viewbox: &TileViewbox,
        background: skia::Color,
    ) {
        self.draw_atlas_to_backbuffer(*viewbox, background);

        // Tile textures are keyed by grid index but positioned in document space.
        // Without `tile_doc_rects` we cannot displace/scale them correctly (e.g.
        // right after zoom invalidation); the atlas backdrop alone is enough.
        if self.atlas.tile_doc_rects.is_empty() {
            return;
        }

        let batch = self.tiles.build_atlas_draw_batch_for_doc_rects(
            viewbox,
            tile_viewbox,
            &self.atlas.tile_doc_rects,
        );
        if batch.is_empty() {
            return;
        }

        let sampling = self.tile_atlas_sampling();

        let canvas = self.backbuffer.canvas();
        canvas.save();
        canvas.reset_matrix();

        canvas.draw_atlas(
            &self.tile_atlas.image_snapshot(),
            &batch.transforms,
            &batch.textures,
            None,
            skia::BlendMode::SrcOver,
            sampling,
            None,
            None,
        );
        canvas.restore();
    }

    pub fn margins(&self) -> skia::ISize {
        self.margins
    }

    pub fn resize(&mut self, new_width: i32, new_height: i32) -> Result<()> {
        let gpu_state = get_gpu_state();

        self.reset_from_target(gpu_state.create_target_surface(new_width, new_height)?)?;
        Ok(())
    }

    pub fn snapshot(&mut self, id: SurfaceId) -> skia::Image {
        let surface = self.get_mut(id);
        surface.image_snapshot()
    }

    pub fn filter_size(&self) -> (i32, i32) {
        (self.filter.width(), self.filter.height())
    }

    pub fn base64_snapshot(&mut self, id: SurfaceId) -> Result<String> {
        let surface = self.get_mut(id);
        let image = surface.image_snapshot();
        let mut context = surface.direct_context();
        let encoded_image = image
            .encode(context.as_mut(), skia::EncodedImageFormat::PNG, None)
            .ok_or(Error::CriticalError("Failed to encode image".to_string()))?;
        Ok(general_purpose::STANDARD.encode(encoded_image.as_bytes()))
    }

    pub fn base64_snapshot_rect(
        &mut self,
        id: SurfaceId,
        irect: skia::IRect,
    ) -> Result<Option<String>> {
        let surface = self.get_mut(id);
        if let Some(image) = surface.image_snapshot_with_bounds(irect) {
            let mut context = surface.direct_context();
            let encoded_image = image
                .encode(context.as_mut(), skia::EncodedImageFormat::PNG, None)
                .ok_or(Error::CriticalError("Failed to encode image".to_string()))?;
            Ok(Some(
                general_purpose::STANDARD.encode(encoded_image.as_bytes()),
            ))
        } else {
            Ok(None)
        }
    }

    pub fn snapshot_rect(&mut self, id: SurfaceId, irect: skia::IRect) -> Option<skia::Image> {
        let surface = self.get_mut(id);
        surface.image_snapshot_with_bounds(irect)
    }

    /// Returns a mutable reference to the canvas and automatically marks
    /// render surfaces as dirty when accessed. This tracks which surfaces
    /// have content for optimization purposes.
    pub fn canvas_and_mark_dirty(&mut self, id: SurfaceId) -> &skia::Canvas {
        // Automatically mark render surfaces as dirty when accessed
        // This tracks which surfaces have content for optimization
        match id {
            SurfaceId::Fills
            | SurfaceId::Strokes
            | SurfaceId::InnerShadows
            | SurfaceId::TextDropShadows => {
                self.mark_dirty(id);
            }
            _ => {}
        }
        self.canvas(id)
    }

    /// Returns a mutable reference to the canvas without any side effects.
    /// Use this when you only need to read or manipulate the canvas state
    /// without marking the surface as dirty.
    pub fn canvas(&mut self, id: SurfaceId) -> &skia::Canvas {
        self.get_mut(id).canvas()
    }

    pub fn surface_clone(&self, id: SurfaceId) -> skia::Surface {
        self.get(id).clone()
    }

    /// Marks a surface as having content (dirty)
    pub fn mark_dirty(&mut self, id: SurfaceId) {
        self.dirty_surfaces |= id as u32;
    }

    /// Checks if a surface has content
    pub fn is_dirty(&self, id: SurfaceId) -> bool {
        (self.dirty_surfaces & id as u32) != 0
    }

    /// Clears the dirty flag for a surface or set of surfaces
    pub fn clear_dirty(&mut self, ids: u32) {
        self.dirty_surfaces &= !ids;
    }

    /// Clears all dirty flags
    pub fn clear_all_dirty(&mut self) {
        self.dirty_surfaces = 0;
    }

    pub fn flush(&mut self, id: SurfaceId) {
        let gpu_state = get_gpu_state();
        let surface = self.get_mut(id);
        gpu_state.context.flush_surface(surface);
    }

    pub fn flush_and_submit(&mut self, id: SurfaceId) {
        let gpu_state = get_gpu_state();
        let surface = self.get_mut(id);
        gpu_state.context.flush_and_submit_surface(surface, None);
    }

    pub fn draw_into(&mut self, from: SurfaceId, to: SurfaceId, paint: Option<&skia::Paint>) {
        let sampling_options = self.sampling_options;

        self.get_mut(from).clone().draw(
            self.canvas_and_mark_dirty(to),
            (0.0, 0.0),
            sampling_options,
            paint,
        );
    }

    pub fn cache_dimensions(&self) -> skia::ISize {
        skia::ISize::new(self.cache.width(), self.cache.height())
    }

    pub fn apply_mut(&mut self, ids: u32, mut f: impl FnMut(&mut skia::Surface)) {
        performance::begin_measure!("apply_mut::flags");
        if ids & SurfaceId::Target as u32 != 0 {
            f(self.get_mut(SurfaceId::Target));
        }
        if ids & SurfaceId::Filter as u32 != 0 {
            f(self.get_mut(SurfaceId::Filter));
        }
        if ids & SurfaceId::Current as u32 != 0 {
            f(self.get_mut(SurfaceId::Current));
        }
        if ids & SurfaceId::Cache as u32 != 0 {
            f(self.get_mut(SurfaceId::Cache));
        }
        if ids & SurfaceId::Backbuffer as u32 != 0 {
            f(self.get_mut(SurfaceId::Backbuffer));
        }
        if ids & SurfaceId::Fills as u32 != 0 {
            f(self.get_mut(SurfaceId::Fills));
        }
        if ids & SurfaceId::Strokes as u32 != 0 {
            f(self.get_mut(SurfaceId::Strokes));
        }
        if ids & SurfaceId::InnerShadows as u32 != 0 {
            f(self.get_mut(SurfaceId::InnerShadows));
        }
        if ids & SurfaceId::TextDropShadows as u32 != 0 {
            f(self.get_mut(SurfaceId::TextDropShadows));
        }
        if ids & SurfaceId::DropShadows as u32 != 0 {
            f(self.get_mut(SurfaceId::DropShadows));
        }
        if ids & SurfaceId::Debug as u32 != 0 {
            f(self.get_mut(SurfaceId::Debug));
        }
        if ids & SurfaceId::Export as u32 != 0 {
            f(self.get_mut(SurfaceId::Export));
        }
        performance::begin_measure!("apply_mut::flags");
    }

    pub fn get_render_context_translation(
        &mut self,
        render_area: skia::Rect,
        scale: f32,
    ) -> (f32, f32) {
        (
            -render_area.left() + self.margins.width as f32 / scale,
            -render_area.top() + self.margins.height as f32 / scale,
        )
    }

    pub fn update_render_context(&mut self, render_area: skia::Rect, scale: f32) {
        let translation = self.get_render_context_translation(render_area, scale);

        // When context changes (zoom/pan/tile), clear intermediate surfaces so
        // residual content from the previous tile cannot leak into the next.
        let surface_ids = SurfaceId::Fills as u32
            | SurfaceId::Strokes as u32
            | SurfaceId::InnerShadows as u32
            | SurfaceId::TextDropShadows as u32
            | SurfaceId::DropShadows as u32;

        self.apply_mut(surface_ids, |s| {
            s.canvas().clear(skia::Color::TRANSPARENT);
        });

        // Dirty means "has content to composite", not "transform was updated".
        // After a clear the surfaces are empty; leaving them dirty made the
        // first `draw_shape_surface_stack_into` on each tile blit empty
        // Fills/Strokes/shadows into Current (useless GPU ops / ops-task noise).
        self.clear_dirty(surface_ids);

        self.apply_mut(surface_ids, |s| {
            let canvas = s.canvas();
            canvas.reset_matrix();
            canvas.scale((scale, scale));
            canvas.translate(translation);
        });
    }

    #[inline(always)]
    pub fn get_mut(&mut self, id: SurfaceId) -> &mut skia::Surface {
        match id {
            SurfaceId::Target => &mut self.target,
            SurfaceId::Filter => &mut self.filter,
            SurfaceId::Cache => &mut self.cache,
            SurfaceId::Backbuffer => &mut self.backbuffer,
            SurfaceId::Current => &mut self.current,
            SurfaceId::DropShadows => &mut self.drop_shadows,
            SurfaceId::InnerShadows => &mut self.inner_shadows,
            SurfaceId::TextDropShadows => &mut self.text_drop_shadows,
            SurfaceId::Fills => &mut self.shape_fills,
            SurfaceId::Strokes => &mut self.shape_strokes,
            SurfaceId::Debug => &mut self.debug,
            SurfaceId::UI => &mut self.ui,
            SurfaceId::Export => &mut self.export,
            SurfaceId::Atlas => &mut self.atlas.surface,
            SurfaceId::TileAtlas => &mut self.tile_atlas,
        }
    }

    #[inline(always)]
    fn get(&self, id: SurfaceId) -> &skia::Surface {
        match id {
            SurfaceId::Target => &self.target,
            SurfaceId::Filter => &self.filter,
            SurfaceId::Cache => &self.cache,
            SurfaceId::Backbuffer => &self.backbuffer,
            SurfaceId::Current => &self.current,
            SurfaceId::DropShadows => &self.drop_shadows,
            SurfaceId::InnerShadows => &self.inner_shadows,
            SurfaceId::TextDropShadows => &self.text_drop_shadows,
            SurfaceId::Fills => &self.shape_fills,
            SurfaceId::Strokes => &self.shape_strokes,
            SurfaceId::Debug => &self.debug,
            SurfaceId::UI => &self.ui,
            SurfaceId::Export => &self.export,
            SurfaceId::Atlas => &self.atlas.surface,
            SurfaceId::TileAtlas => &self.tile_atlas,
        }
    }

    pub fn surface_size(&self, id: SurfaceId) -> (i32, i32) {
        let s = self.get(id);
        (s.width(), s.height())
    }

    /// Copy the current `Backbuffer` contents into `Target`.
    /// This is a GPU→GPU copy via Skia (no ReadPixels).
    ///
    /// `Target` is cleared to `background` first so UI overlay pixels (guides,
    /// grid) from the previous frame are fully erased. Without this, `SrcOver`
    /// compositing would keep stale overlay pixels wherever the backbuffer is
    /// transparent.
    pub fn copy_backbuffer_to_target(&mut self, background: skia::Color) {
        let sampling_options = self.sampling_options;
        let canvas = self.target.canvas();
        canvas.clear(background);
        self.backbuffer.draw(
            canvas,
            (0.0, 0.0),
            sampling_options,
            Some(&skia::Paint::default()),
        );
    }

    /// Replace `Target` pixels with `Backbuffer` (Src blend).
    ///
    /// Used for viewer masked passes: transparent backbuffer regions must not
    /// preserve prior `Target` content from an earlier pass.
    pub fn copy_backbuffer_to_target_replace(&mut self) {
        let sampling_options = self.sampling_options;
        let mut paint = skia::Paint::default();
        paint.set_blend_mode(skia::BlendMode::Src);
        self.backbuffer.draw(
            self.target.canvas(),
            (0.0, 0.0),
            sampling_options,
            Some(&paint),
        );
    }

    pub fn clear_target(&mut self, color: skia::Color) {
        self.target.canvas().clear(color);
    }

    pub fn clear_tile_atlas(&mut self) {
        self.tile_atlas.canvas().clear(skia::Color::TRANSPARENT);
    }

    fn reset_from_target(&mut self, target: skia::Surface) -> Result<()> {
        let dim = (target.width(), target.height());
        self.target = target;
        self.filter = self
            .target
            .new_surface_with_dimensions(dim)
            .ok_or(Error::CriticalError("Failed to create surface".to_string()))?;
        self.backbuffer = self
            .target
            .new_surface_with_dimensions(dim)
            .ok_or(Error::CriticalError("Failed to create surface".to_string()))?;
        self.debug = self
            .target
            .new_surface_with_dimensions(dim)
            .ok_or(Error::CriticalError("Failed to create surface".to_string()))?;
        self.ui = self
            .target
            .new_surface_with_dimensions(dim)
            .ok_or(Error::CriticalError("Failed to create surface".to_string()))?;

        Ok(())
    }

    pub fn resize_cache(
        &mut self,
        cache_dims: skia::ISize,
        interest_area_threshold: i32,
    ) -> Result<()> {
        self.cache = self
            .target
            .new_surface_with_dimensions(cache_dims)
            .ok_or(Error::CriticalError("Failed to create surface".to_string()))?;
        self.cache.canvas().reset_matrix();
        self.cache.canvas().translate((
            (interest_area_threshold * TILE_SIZE) as f32,
            (interest_area_threshold * TILE_SIZE) as f32,
        ));
        Ok(())
    }

    pub fn resize_cache_from_viewbox(
        &mut self,
        viewbox: &Viewbox,
        cached_viewbox: &Viewbox,
        interest_area_threshold: i32,
    ) -> Result<()> {
        let viewbox_cache_size = get_cache_size(viewbox, interest_area_threshold);
        let cached_viewbox_cache_size = get_cache_size(cached_viewbox, interest_area_threshold);
        // Only resize cache if the new size is larger than the cached size
        // This avoids unnecessary surface recreations when the cache size decreases
        if viewbox_cache_size.width > cached_viewbox_cache_size.width
            || viewbox_cache_size.height > cached_viewbox_cache_size.height
        {
            return self.resize_cache(viewbox_cache_size, interest_area_threshold);
        }
        Ok(())
    }

    pub fn draw_rect_to(
        &mut self,
        id: SurfaceId,
        shape: &Shape,
        paint: &Paint,
        outset: Option<f32>,
        inset: Option<f32>,
    ) {
        let mut rect = if let Some(s) = outset.filter(|&s| s > 0.0) {
            let mut r = shape.selrect;
            r.outset((s, s));
            r
        } else {
            shape.selrect
        };
        if let Some(eps) = inset.filter(|&e| e > 0.0) {
            rect.inset((eps, eps));
        }
        if let Some(corners) = shape.shape_type.corners() {
            let corners = if let Some(eps) = inset.filter(|&e| e > 0.0) {
                let mut c = corners;
                for r in c.iter_mut() {
                    r.x = (r.x - eps).max(0.0);
                    r.y = (r.y - eps).max(0.0);
                }
                c
            } else {
                corners
            };
            let rrect = RRect::new_rect_radii(rect, &corners);
            self.canvas_and_mark_dirty(id).draw_rrect(rrect, paint);
        } else {
            self.canvas_and_mark_dirty(id).draw_rect(rect, paint);
        }
    }

    pub fn draw_circle_to(
        &mut self,
        id: SurfaceId,
        shape: &Shape,
        paint: &Paint,
        outset: Option<f32>,
        inset: Option<f32>,
    ) {
        let mut rect = if let Some(s) = outset.filter(|&s| s > 0.0) {
            let mut r = shape.selrect;
            r.outset((s, s));
            r
        } else {
            shape.selrect
        };
        if let Some(eps) = inset.filter(|&e| e > 0.0) {
            rect.inset((eps, eps));
        }
        self.canvas_and_mark_dirty(id).draw_oval(rect, paint);
    }

    pub fn draw_path_to(
        &mut self,
        id: SurfaceId,
        shape: &Shape,
        paint: &Paint,
        outset: Option<f32>,
        inset: Option<f32>,
    ) {
        if let Some(path) = shape.get_skia_path() {
            let canvas = self.canvas_and_mark_dirty(id);
            if let Some(s) = outset.filter(|&s| s > 0.0) {
                // Draw path as a thick stroke to get outset (expanded) silhouette
                let mut stroke_paint = paint.clone();
                stroke_paint.set_stroke_width(s * 2.0);
                canvas.draw_path(&path, &stroke_paint);
            } else if let Some(eps) = inset.filter(|&e| e > 0.0) {
                // Wrap fill + clear in a save_layer so the BlendMode::Clear
                // only erases the current shape's fill, not other shapes
                // already drawn on this surface (avoids white seams at
                // intersections of shapes with inner strokes).
                let layer_rec = skia::canvas::SaveLayerRec::default();
                canvas.save_layer(&layer_rec);
                canvas.draw_path(&path, paint);
                let mut clear_paint = skia::Paint::default();
                clear_paint.set_style(skia::PaintStyle::Stroke);
                clear_paint.set_stroke_width(eps * 2.0);
                clear_paint.set_blend_mode(skia::BlendMode::Clear);
                clear_paint.set_anti_alias(paint.is_anti_alias());
                canvas.draw_path(&path, &clear_paint);
                canvas.restore();
            } else {
                canvas.draw_path(&path, paint);
            }
        }
    }

    /// Full backbuffer clear (viewer layer passes must not reuse prior pass pixels).
    pub fn clear_backbuffer(&mut self, color: skia::Color) {
        self.backbuffer.canvas().clear(color);
    }

    pub fn clear_backbuffer_rect(&mut self, rect: skia::Rect, color: skia::Color) {
        let mut paint = Paint::default();
        paint.set_color(color);
        self.backbuffer.canvas().draw_rect(rect, &paint);
    }

    pub fn reset(&mut self, color: skia::Color) {
        self.canvas(SurfaceId::Fills).restore_to_count(1);
        self.canvas(SurfaceId::InnerShadows).restore_to_count(1);
        self.canvas(SurfaceId::TextDropShadows).restore_to_count(1);
        self.canvas(SurfaceId::DropShadows).restore_to_count(1);
        self.canvas(SurfaceId::Strokes).restore_to_count(1);
        self.canvas(SurfaceId::Current).restore_to_count(1);
        self.canvas(SurfaceId::Export).restore_to_count(1);
        self.apply_mut(
            SurfaceId::Fills as u32
                | SurfaceId::Strokes as u32
                | SurfaceId::Current as u32
                | SurfaceId::InnerShadows as u32
                | SurfaceId::TextDropShadows as u32
                | SurfaceId::DropShadows as u32
                | SurfaceId::Export as u32,
            |s| {
                s.canvas().clear(color).reset_matrix();
            },
        );

        self.canvas(SurfaceId::Debug)
            .clear(skia::Color::TRANSPARENT)
            .reset_matrix();

        self.canvas(SurfaceId::UI)
            .clear(skia::Color::TRANSPARENT)
            .reset_matrix();

        // Clear all dirty flags after reset
        self.clear_all_dirty();
    }

    /// Reset render surfaces for interactive transforms without clearing `Target`.
    /// Keeping `Target` avoids having to redraw an atlas backdrop each frame; we
    /// then overwrite only the tiles that changed.
    pub fn reset_interactive_transform(&mut self, color: skia::Color) {
        self.canvas(SurfaceId::Fills).restore_to_count(1);
        self.canvas(SurfaceId::InnerShadows).restore_to_count(1);
        self.canvas(SurfaceId::TextDropShadows).restore_to_count(1);
        self.canvas(SurfaceId::DropShadows).restore_to_count(1);
        self.canvas(SurfaceId::Strokes).restore_to_count(1);
        self.canvas(SurfaceId::Current).restore_to_count(1);
        self.canvas(SurfaceId::Export).restore_to_count(1);

        // Clear tile-sized/intermediate surfaces; leave Target intact.
        self.apply_mut(
            SurfaceId::Fills as u32
                | SurfaceId::Strokes as u32
                | SurfaceId::Current as u32
                | SurfaceId::InnerShadows as u32
                | SurfaceId::TextDropShadows as u32
                | SurfaceId::DropShadows as u32
                | SurfaceId::Export as u32,
            |s| {
                s.canvas().clear(color).reset_matrix();
            },
        );

        // UI/debug can be redrawn; clearing them is fine.
        self.canvas(SurfaceId::Debug)
            .clear(skia::Color::TRANSPARENT)
            .reset_matrix();

        self.canvas(SurfaceId::UI)
            .clear(skia::Color::TRANSPARENT)
            .reset_matrix();

        self.clear_all_dirty();
    }

    /// Clears the whole cache surface without disturbing its configured transform.
    pub fn clear_cache(&mut self, color: skia::Color) {
        let canvas = self.cache.canvas();
        canvas.save();
        canvas.reset_matrix();
        canvas.clear(color);
        canvas.restore();
    }

    #[allow(clippy::too_many_arguments)]
    pub fn draw_current_tile_into_tile_atlas(
        &mut self,
        tile_viewbox: &TileViewbox,
        tile: &Tile,
        tile_rect: &skia::Rect,
        skip_cache_surface: bool,
        tile_doc_rect: skia::Rect,
        scale: f32,
        view_doc: skia::Rect,
    ) {
        let gpu_state = get_gpu_state();
        let src = skia::Rect::from(TILE_DRAWABLE_RECT);
        let sampling = self.sampling_options;

        // DocAtlas + tile atlas via Surface::draw (no image_snapshot sync).
        let _ = self.atlas.blit_current_drawable_into_atlas(
            gpu_state,
            &mut self.current,
            src,
            tile_doc_rect,
            sampling,
            scale,
            view_doc,
        );
        let key = TileCacheKey::new(*tile, scale);
        self.atlas.tile_doc_rects.insert(key, tile_doc_rect);

        let mut tile_doc_rects = std::mem::take(&mut self.atlas.tile_doc_rects);
        let tile_ref = self
            .tiles
            .add(tile_viewbox, tile, scale, view_doc, &mut tile_doc_rects);
        self.atlas.tile_doc_rects = tile_doc_rects;
        let mut current = self.current.clone();
        blit_drawable_into_tile_atlas_slot(
            &mut current,
            self.tile_atlas.canvas(),
            src,
            tile_ref.rect,
            self.tiles.slot_size(),
        );

        if !skip_cache_surface {
            // Optional legacy Cache surface fill (debug). Pan/zoom preview
            // uses DocAtlas + tile-atlas textures via render_from_cache.
            let mut current = self.current.clone();
            draw_surface_src_rect_to_dst(
                &mut current,
                self.cache.canvas(),
                src,
                *tile_rect,
                sampling,
            );
        }
    }

    pub fn has_cached_tile_surface(&self, tile: Tile, scale: f32) -> bool {
        self.tiles.has(tile, scale)
    }

    /// Builds a 1:1 workspace-pixel snapshot for `src_doc_bounds` / `src_irect` into
    /// `scratch`, then returns the sub-region `[0, out_w) × [0, out_h)` as an image.
    ///
    /// `scratch` must be at least `out_w × out_h` pixels — the caller is responsible
    /// for allocating (and **reusing across shapes**) a surface large enough to hold
    /// the largest window needed in one `rebuild_backbuffer_crop_cache` pass.
    ///
    /// `atlas_snap` is a pre-snapshotted view of the persistent atlas produced by
    /// [`Surfaces::atlas.snapshot_for_drag_crop`]; pass `None` when no atlas exists.
    ///
    /// For each tile cell intersecting `src_doc_bounds`: draws from
    /// [`TileTextureCache`] when present; otherwise samples the atlas.
    #[allow(clippy::too_many_arguments)]
    pub fn try_snapshot_doc_rect_from_tiles_and_atlas(
        &mut self,
        scratch: &mut skia::Surface,
        atlas_snap: Option<&(skia::Image, f32, skia::Point)>,
        src_doc_bounds: skia::Rect,
        src_irect: IRect,
        out_w: i32,
        out_h: i32,
        vb_left: f32,
        vb_top: f32,
        scale: f32,
    ) -> Option<skia::Image> {
        if out_w <= 0 || out_h <= 0 || src_doc_bounds.is_empty() {
            return None;
        }

        let canvas = scratch.canvas();
        canvas.clear(skia::Color::TRANSPARENT);

        let tile_size = tiles::get_tile_size(scale);
        let tr = tiles::get_tiles_for_rect(src_doc_bounds, tile_size);
        let ix0 = src_irect.left as f32;
        let iy0 = src_irect.top as f32;
        let paint = skia::Paint::default();

        for ty in tr.y1()..=tr.y2() {
            for tx in tr.x1()..=tr.x2() {
                let tile = Tile(tx, ty);
                let tile_doc = tiles::get_tile_rect(tile, scale);
                let mut clip_doc = tile_doc;
                if !clip_doc.intersect(src_doc_bounds) || clip_doc.is_empty() {
                    continue;
                }

                let dst = skia::Rect::from_ltrb(
                    (clip_doc.left - vb_left) * scale - ix0,
                    (clip_doc.top - vb_top) * scale - iy0,
                    (clip_doc.right - vb_left) * scale - ix0,
                    (clip_doc.bottom - vb_top) * scale - iy0,
                );

                if let Some(tile_ref) = self.tiles.get(tile, scale) {
                    let bounds = skia::IRect::from_ltrb(
                        tile_ref.rect.left as i32,
                        tile_ref.rect.top as i32,
                        tile_ref.rect.right as i32,
                        tile_ref.rect.bottom as i32,
                    );
                    let Some(tile_image) = self.tile_atlas.image_snapshot_with_bounds(bounds)
                    else {
                        panic!("Cannot retrieve tile image");
                    };
                    let iw = tile_image.width() as f32;
                    let ih = tile_image.height() as f32;
                    let td_w = tile_doc.width().max(1e-6);
                    let td_h = tile_doc.height().max(1e-6);

                    let src = skia::Rect::from_ltrb(
                        ((clip_doc.left - tile_doc.left) / td_w) * iw,
                        ((clip_doc.top - tile_doc.top) / td_h) * ih,
                        ((clip_doc.right - tile_doc.left) / td_w) * iw,
                        ((clip_doc.bottom - tile_doc.top) / td_h) * ih,
                    );

                    canvas.draw_image_rect(
                        tile_image,
                        Some((&src, skia::canvas::SrcRectConstraint::Fast)),
                        dst,
                        &paint,
                    );
                } else {
                    let snap = atlas_snap?;
                    let (atlas, a_scale, origin) = (&snap.0, snap.1, snap.2);
                    let sx = (clip_doc.left - origin.x) * a_scale;
                    let sy = (clip_doc.top - origin.y) * a_scale;
                    let sw = clip_doc.width() * a_scale;
                    let sh = clip_doc.height() * a_scale;
                    if sw <= 0.0 || sh <= 0.0 {
                        continue;
                    }
                    let src = skia::Rect::from_xywh(sx, sy, sw, sh);
                    canvas.draw_image_rect(
                        atlas,
                        Some((&src, skia::canvas::SrcRectConstraint::Fast)),
                        dst,
                        &paint,
                    );
                }
            }
        }

        scratch.image_snapshot_with_bounds(IRect::new(0, 0, out_w, out_h))
    }

    pub fn remove_cached_tile_surface(&mut self, tile: Tile) {
        let gpu_state = get_gpu_state();
        // Mark tile as invalid
        // Old content stays visible until new tile overwrites it atomically,
        // preventing flickering during tile re-renders.
        self.tiles.remove(tile);
        // Also clear the corresponding region in the persistent atlas to avoid
        // leaving stale pixels when shapes move/delete.
        let keys: Vec<_> = self
            .atlas
            .tile_doc_rects
            .keys()
            .copied()
            .filter(|key| key.tile == tile)
            .collect();
        for key in keys {
            let _ = self.atlas.clear_tile_in_atlas(gpu_state, key);
        }
    }

    /// Drop one (tile, scale) entry; leave other zoom levels alone.
    pub fn remove_cached_tile_surface_at(&mut self, tile: Tile, scale: f32) {
        let gpu_state = get_gpu_state();
        self.tiles.remove_at(tile, scale);
        let key = TileCacheKey::new(tile, scale);
        let _ = self.atlas.clear_tile_in_atlas(gpu_state, key);
    }

    /// Evict every cached tile whose stored doc rect intersects `doc_rect`.
    pub fn invalidate_cached_tiles_intersecting(&mut self, doc_rect: skia::Rect) {
        if doc_rect.is_empty() {
            return;
        }

        let keys: Vec<TileCacheKey> = self
            .atlas
            .tile_doc_rects
            .iter()
            .filter_map(|(key, rect)| {
                (!rect.is_empty() && rect.intersects(doc_rect)).then_some(*key)
            })
            .collect();

        let gpu_state = get_gpu_state();
        for key in keys {
            self.tiles.remove_at(key.tile, key.scale());
            let _ = self.atlas.clear_tile_in_atlas(gpu_state, key);
        }
        self.atlas.clear_doc_rect_in_atlas_clipped(doc_rect);
    }

    /// Draws the current tile directly to the backbuffer and cache surfaces without
    /// creating a snapshot. This avoids GPU stalls from ReadPixels but doesn't
    /// populate the tile texture cache (suitable for one-shot renders like tests).
    pub fn draw_current_tile_into_backbuffer(
        &mut self,
        tile_rect: &skia::Rect,
        _color: skia::Color,
        draw_on_cache: DrawOnCache,
    ) {
        let sampling_options = self.sampling_options;
        let src_rect = IRect::from_xywh(
            self.margins.width,
            self.margins.height,
            self.current.width() - TILE_SIZE_MULTIPLIER * self.margins.width,
            self.current.height() - TILE_SIZE_MULTIPLIER * self.margins.height,
        );
        let src_rect_f = skia::Rect::from(src_rect);

        let backbuffer_canvas = self.backbuffer.canvas();

        // Draw background
        // let mut paint = skia::Paint::default();
        // paint.set_color(color);
        // backbuffer_canvas.draw_rect(tile_rect, &paint);

        let dst = skia::Rect::from_xywh(
            tile_rect.left,
            tile_rect.top,
            src_rect_f.width(),
            src_rect_f.height(),
        );

        // Draw current surface directly to target (no snapshot)
        draw_surface_src_rect_to_dst(
            &mut self.current,
            backbuffer_canvas,
            src_rect_f,
            dst,
            sampling_options,
        );

        // Also draw to cache for render_from_cache
        if draw_on_cache == DrawOnCache::Yes {
            draw_surface_src_rect_to_dst(
                &mut self.current,
                self.cache.canvas(),
                src_rect_f,
                dst,
                sampling_options,
            );
        }
    }

    /// Full cache reset: clears both the tile texture cache and the cache canvas.
    /// Used by `rebuild_tiles` (full rebuild). For shallow rebuilds that preserve
    /// the cache canvas for scaled previews, use `invalidate_tile_cache` instead.
    pub fn remove_cached_tiles(&mut self, color: skia::Color) {
        self.tiles.clear();
        self.atlas.tile_doc_rects.clear();
        self.cache.canvas().clear(color);
    }

    /// Invalidate the tile texture cache without clearing the cache canvas.
    /// This forces all tiles to be re-rendered, but preserves the cache canvas
    /// so that `render_from_cache` can still show a scaled preview of the old
    /// content while new tiles are being rendered.
    pub fn invalidate_tile_cache(&mut self) {
        self.tiles.clear();
        self.atlas.tile_doc_rects.clear();
    }

    pub fn gc(&mut self) {
        self.tiles.gc();
    }

    pub fn resize_export_surface(&mut self, scale: f32, rect: skia::Rect) {
        let target_w = (scale * rect.width()).ceil() as i32;
        let target_h = (scale * rect.height()).ceil() as i32;

        let max_w = i32::max(self.extra_tile_dims.width, target_w);
        let max_h = i32::max(self.extra_tile_dims.height, target_h);

        if max_w > self.extra_tile_dims.width || max_h > self.extra_tile_dims.height {
            self.extra_tile_dims = skia::ISize::new(max_w, max_h);

            if let Some(surface) = self
                .drop_shadows
                .new_surface_with_dimensions((max_w, max_h))
            {
                self.drop_shadows = surface;
            }

            if let Some(surface) = self
                .inner_shadows
                .new_surface_with_dimensions((max_w, max_h))
            {
                self.inner_shadows = surface;
            }

            if let Some(surface) = self
                .text_drop_shadows
                .new_surface_with_dimensions((max_w, max_h))
            {
                self.text_drop_shadows = surface;
            }

            if let Some(surface) = self
                .shape_strokes
                .new_surface_with_dimensions((max_w, max_h))
            {
                self.shape_strokes = surface;
            }

            if let Some(surface) = self
                .shape_strokes
                .new_surface_with_dimensions((max_w, max_h))
            {
                self.shape_fills = surface;
            }
        }

        if let Some(surface) = self
            .export
            .new_surface_with_dimensions((target_w, target_h))
        {
            self.export = surface;
        }
    }
}

#[derive(Debug, Clone)]
pub struct TileAtlasTextureRef {
    pub index: usize,
    pub rect: skia::Rect,
}

impl TileAtlasTextureRef {
    pub fn new(index: usize, rect: skia::Rect) -> Self {
        Self { index, rect }
    }
}

pub struct TileAtlasTextureProvider {
    pub index: usize,
    pub length: usize,
    pub in_use: Vec<bool>,
    pub rects: Vec<Rect>,
}

impl TileAtlasTextureProvider {
    pub fn new(texture_width: i32, texture_height: i32, tile_size: i32) -> Self {
        let cols = texture_width / tile_size;
        let rows = texture_height / tile_size;
        let length = (cols * rows) as usize;
        let mut rects = Vec::with_capacity(length);
        for row in 0..rows {
            for col in 0..cols {
                let left = col as f32 * tile_size as f32;
                let top = row as f32 * tile_size as f32;
                let right = left + tile_size as f32;
                let bottom = top + tile_size as f32;
                rects.push(Rect::new(left, top, right, bottom));
            }
        }
        Self {
            index: 0,
            length,
            in_use: vec![false; length],
            rects,
        }
    }

    pub fn allocate(&mut self) -> Option<TileAtlasTextureRef> {
        let start = self.index;
        loop {
            if !self.in_use[self.index] {
                self.in_use[self.index] = true;
                return Some(TileAtlasTextureRef::new(self.index, self.rects[self.index]));
            }

            self.index = (self.index + 1) % self.length;
            if self.index == start {
                return None;
            }
        }
    }

    pub fn deallocate(&mut self, reference: TileAtlasTextureRef) -> bool {
        // In this case the user of the provider it's trying to release
        // a reference already freed.
        if !self.in_use[reference.index] {
            return false;
        }
        self.in_use[reference.index] = false;
        self.index = reference.index;
        true
    }
}

pub struct TileTextureCache {
    tile_size: f32,
    slot_size: i32,
    provider: TileAtlasTextureProvider,
    transforms: Vec<skia::RSXform>,
    textures: Vec<skia::Rect>,
    grid: HashMap<TileCacheKey, TileAtlasTextureRef>,
    removed: HashSet<TileCacheKey>,
}

pub struct AtlasDrawBatch {
    pub transforms: Vec<skia::RSXform>,
    pub textures: Vec<skia::Rect>,
}

impl AtlasDrawBatch {
    pub fn is_empty(&self) -> bool {
        self.transforms.is_empty()
    }
}

impl TileTextureCache {
    pub fn new(texture_width: i32, texture_height: i32) -> Self {
        let capacity = ((texture_width / TILE_SIZE) * (texture_height / TILE_SIZE)) as usize;
        Self {
            tile_size: tiles::TILE_SIZE,
            slot_size: TILE_SIZE,
            provider: TileAtlasTextureProvider::new(texture_width, texture_height, TILE_SIZE),
            transforms: Vec::with_capacity(capacity),
            textures: Vec::with_capacity(capacity),
            grid: HashMap::with_capacity(capacity),
            removed: HashSet::with_capacity(capacity),
        }
    }

    pub fn slot_size(&self) -> i32 {
        self.slot_size
    }

    fn dest_scale(&self) -> f32 {
        tiles::tile_atlas_compose_scale(self.slot_size)
    }

    pub fn repack(&mut self, texture_width: i32, texture_height: i32, slot_size: i32) {
        let capacity = ((texture_width / slot_size) * (texture_height / slot_size)) as usize;
        self.slot_size = slot_size;
        self.provider = TileAtlasTextureProvider::new(texture_width, texture_height, slot_size);
        self.transforms = Vec::with_capacity(capacity);
        self.textures = Vec::with_capacity(capacity);
        self.grid = HashMap::with_capacity(capacity);
        self.removed = HashSet::with_capacity(capacity);
    }

    fn gc(&mut self) {
        // Drain so soft-deleted keys cannot accumulate forever (scale bits make
        // TileCacheKey rarely repeat across zoom levels).
        for key in self.removed.drain() {
            if let Some(tile_ref) = self.grid.remove(&key) {
                self.provider.deallocate(tile_ref);
            }
        }
    }

    fn gc_non_visible(
        &mut self,
        tile_viewbox: &TileViewbox,
        scale: f32,
        view_doc: skia::Rect,
        tile_doc_rects: &mut HashMap<TileCacheKey, skia::Rect>,
    ) {
        // Evict by document coverage, not grid index: other-scale tiles can
        // still cover the viewport even when their index is outside visible_rect.
        let mut offscreen = Vec::new();
        let mut other_scale_onscreen = Vec::new();

        for key in self.grid.keys() {
            if self.removed.contains(key) {
                continue;
            }
            if key.matches_scale(scale) && tile_viewbox.is_visible(&key.tile) {
                continue;
            }

            let intersects = tile_doc_rects
                .get(key)
                .is_some_and(|doc_rect| !doc_rect.is_empty() && doc_rect.intersects(view_doc));

            if intersects {
                if !key.matches_scale(scale) {
                    other_scale_onscreen.push(*key);
                }
            } else {
                offscreen.push(*key);
            }
        }

        let mut marked = Vec::with_capacity(TEXTURES_BATCH_DELETE);
        marked.extend(offscreen.into_iter().take(TEXTURES_BATCH_DELETE));
        if marked.len() < TEXTURES_BATCH_DELETE {
            let remaining = TEXTURES_BATCH_DELETE - marked.len();
            marked.extend(other_scale_onscreen.into_iter().take(remaining));
        }

        for key in marked.iter() {
            if let Some(tile_ref) = self.grid.remove(key) {
                self.provider.deallocate(tile_ref);
            }
            tile_doc_rects.remove(key);
        }
    }

    pub fn update(&mut self, viewbox: &Viewbox, tile_viewbox: &TileViewbox) {
        let dest_scale = self.dest_scale();
        let scale = viewbox.get_scale();
        if self.transforms.len() != tile_viewbox.visible_rect.len() as usize {
            self.transforms.resize(
                tile_viewbox.visible_rect.len() as usize,
                skia::RSXform::new(dest_scale, 0.0, Point::default()),
            );
        }

        if self.textures.len() != tile_viewbox.visible_rect.len() as usize {
            self.textures.resize(
                tile_viewbox.visible_rect.len() as usize,
                skia::Rect::new_empty(),
            );
        }

        for texture in self.textures.iter_mut() {
            texture.set_empty();
        }

        let offset = viewbox.get_offset();
        let mut index = 0;
        for y in tile_viewbox.visible_rect.top()..=tile_viewbox.visible_rect.bottom() {
            for x in tile_viewbox.visible_rect.left()..=tile_viewbox.visible_rect.right() {
                let key = TileCacheKey::new(Tile(x, y), scale);

                let Some(tile_ref) = self.grid.get(&key) else {
                    continue;
                };

                if self.removed.contains(&key) {
                    continue;
                }

                let (tx, ty) = tiles::tile_screen_xy(Tile(x, y), self.tile_size, offset);
                self.transforms[index] = skia::RSXform::new(dest_scale, 0.0, (tx, ty));

                let src = tiles::tile_atlas_content_rect(tile_ref.rect, self.slot_size);
                self.textures[index].set_ltrb(src.left, src.top, src.right, src.bottom);

                index += 1;
            }
        }
    }

    pub fn build_atlas_draw_batch_for_doc_rects(
        &self,
        viewbox: &Viewbox,
        tile_viewbox: &TileViewbox,
        tile_doc_rects: &HashMap<TileCacheKey, skia::Rect>,
    ) -> AtlasDrawBatch {
        let mut transforms = Vec::new();
        let mut textures = Vec::new();

        let s = viewbox.get_scale();
        let view_doc = viewbox.area;

        for y in tile_viewbox.visible_rect.top()..=tile_viewbox.visible_rect.bottom() {
            for x in tile_viewbox.visible_rect.left()..=tile_viewbox.visible_rect.right() {
                let key = TileCacheKey::new(Tile(x, y), s);

                let Some(tile_ref) = self.grid.get(&key) else {
                    continue;
                };

                if self.removed.contains(&key) {
                    continue;
                }

                let doc_rect = tile_doc_rects
                    .get(&key)
                    .copied()
                    .unwrap_or_else(|| tiles::get_tile_rect(key.tile, s));
                if doc_rect.is_empty() || !doc_rect.intersects(view_doc) {
                    continue;
                }

                let src = tiles::tile_atlas_content_rect(tile_ref.rect, self.slot_size);
                let scos = doc_rect.width() * s / src.width();
                let (tx, ty) = tiles::doc_rect_screen_xy(doc_rect, viewbox.pan, s);

                transforms.push(skia::RSXform::new(scos, 0.0, (tx, ty)));
                textures.push(src);
            }
        }

        // Other-scale / off-grid tiles: place via stored doc rect (not current scale).
        for (&key, tile_ref) in &self.grid {
            if self.removed.contains(&key) {
                continue;
            }
            let visible = tile_viewbox.is_visible(&key.tile);
            if key.matches_scale(s) && visible {
                continue;
            }
            if !key.matches_scale(s) && visible && self.has(key.tile, s) {
                continue;
            }

            let Some(doc_rect) = tile_doc_rects.get(&key).copied() else {
                continue;
            };
            if doc_rect.is_empty() || !doc_rect.intersects(view_doc) {
                continue;
            }

            let src = tiles::tile_atlas_content_rect(tile_ref.rect, self.slot_size);
            let (tx, ty) = tiles::doc_rect_screen_xy(doc_rect, viewbox.pan, s);
            let scos = doc_rect.width() * s / src.width();

            transforms.push(skia::RSXform::new(scos, 0.0, (tx, ty)));
            textures.push(src);
        }

        AtlasDrawBatch {
            transforms,
            textures,
        }
    }

    pub fn has(&self, tile: Tile, scale: f32) -> bool {
        let key = TileCacheKey::new(tile, scale);
        self.grid.contains_key(&key) && !self.removed.contains(&key)
    }

    pub fn add(
        &mut self,
        tile_viewbox: &TileViewbox,
        tile: &Tile,
        scale: f32,
        view_doc: skia::Rect,
        tile_doc_rects: &mut HashMap<TileCacheKey, skia::Rect>,
    ) -> TileAtlasTextureRef {
        // Evict against the real slot count (`provider.length`), not the
        // hardcoded capacity — otherwise the guard never fires and the atlas
        // fills up until `allocate()` has no slot left.
        let capacity = self.provider.length.min(TEXTURES_CACHE_CAPACITY);

        if self.grid.len() >= capacity {
            self.gc();
            self.gc_non_visible(tile_viewbox, scale, view_doc, tile_doc_rects);
        }

        let Some(tile_ref) = self.provider.allocate() else {
            panic!("Tile texture allocation failed {}:{}", tile.0, tile.1);
        };
        self.insert(TileCacheKey::new(*tile, scale), tile_ref)
    }

    fn insert(&mut self, key: TileCacheKey, tile_ref: TileAtlasTextureRef) -> TileAtlasTextureRef {
        if let Some(old_ref) = self.grid.insert(key, tile_ref.clone()) {
            self.provider.deallocate(old_ref);
        }

        if self.removed.contains(&key) {
            self.removed.remove(&key);
        }

        tile_ref
    }

    pub fn get(&mut self, tile: Tile, scale: f32) -> Option<&TileAtlasTextureRef> {
        let key = TileCacheKey::new(tile, scale);
        if self.removed.contains(&key) {
            return None;
        }
        self.grid.get(&key)
    }

    pub fn remove(&mut self, tile: Tile) {
        let keys: Vec<_> = self
            .grid
            .keys()
            .copied()
            .filter(|key| key.tile == tile)
            .collect();
        if keys.is_empty() {
            return;
        }
        for key in keys {
            if let Some(tile_ref) = self.grid.get(&key) {
                if tile_ref.index < self.textures.len() {
                    self.textures[tile_ref.index].set_empty();
                }
            }
            self.removed.insert(key);
        }
    }

    pub fn remove_at(&mut self, tile: Tile, scale: f32) {
        let key = TileCacheKey::new(tile, scale);
        let Some(tile_ref) = self.grid.get(&key) else {
            return;
        };
        if tile_ref.index < self.textures.len() {
            self.textures[tile_ref.index].set_empty();
        }
        self.removed.insert(key);
    }

    pub fn clear(&mut self) {
        for k in self.grid.keys() {
            self.removed.insert(*k);
        }
    }
}
