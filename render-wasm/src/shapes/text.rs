use crate::render::text::{decoration_segments, list_marker, list_markers};
use crate::render::text_warp::{
    glyph_clusters, warped_clusters_bounds, BentGlyphs, GlyphCluster, WarpFrame,
};
use crate::{
    math::{Bounds, Matrix, Rect},
    render::{default_font, DEFAULT_EMOJI_FONT},
    utils::Browser,
};

use macros::ToJs;
use skia_safe::textlayout::{RectHeightStyle, RectWidthStyle};
use skia_safe::{
    self as skia,
    paint::{self, Paint},
    textlayout::Affinity,
    textlayout::ParagraphBuilder,
    textlayout::ParagraphStyle,
    textlayout::PlaceholderAlignment,
    textlayout::PlaceholderStyle,
    textlayout::PositionWithAffinity,
    textlayout::TextBaseline,
    Contains,
};

use std::borrow::Cow;
use std::cell::{Cell, RefCell};
use std::collections::HashSet;
use std::rc::Rc;
use unicode_segmentation::UnicodeSegmentation;

use super::text_presentation::{font_families_for, split_presentation_runs, Presentation};
use super::{FontFamily, TextWarp, DEFAULT_TOLERANCE};
use crate::math::Point;
use crate::shapes::{self, merge_fills, Shape, Type, VerticalAlign};
use crate::utils::{get_fallback_fonts, get_font_collection};
use crate::Uuid;

// TODO: maybe move this to the wasm module?
pub type ParagraphBuilderGroup = Vec<ParagraphBuilder>;

/// True when the modifier changes the text layout container (resize), as opposed
/// to rotation/move where glyph layout can be reused.
pub fn modifier_changes_text_layout(base: &Shape, modifier: &Matrix) -> bool {
    let Type::Text(text_content) = &base.shape_type else {
        return false;
    };
    let before = oriented_container_bounds(base);
    let after = before.transform(modifier);
    match text_content.grow_type() {
        GrowType::AutoWidth => {
            !crate::math::is_close_to(before.height(), after.height())
                || (text_content.fill_width
                    && !crate::math::is_close_to(before.width(), after.width()))
        }
        GrowType::AutoHeight | GrowType::Fixed => {
            !crate::math::is_close_to(before.width(), after.width())
        }
    }
}

fn oriented_container_bounds(shape: &Shape) -> Bounds {
    let selrect = shape.selrect();
    let mut bounds = Bounds::new(
        Point::new(selrect.x(), selrect.y()),
        Point::new(selrect.x() + selrect.width(), selrect.y()),
        Point::new(
            selrect.x() + selrect.width(),
            selrect.y() + selrect.height(),
        ),
        Point::new(selrect.x(), selrect.y() + selrect.height()),
    );
    if !shape.transform.is_identity() {
        let mut matrix = shape.transform;
        let center = shape.center();
        matrix.post_translate(center);
        matrix.pre_translate(-center);
        bounds.transform_mut(&matrix);
    }
    bounds
}

#[repr(u8)]
#[derive(Debug, PartialEq, Clone, Copy, ToJs)]
pub enum GrowType {
    Fixed = 0,
    AutoWidth = 1,
    AutoHeight = 2,
}

#[derive(Debug, PartialEq, Copy, Clone)]
pub struct TextContentSize {
    pub width: f32,
    pub height: f32,
    pub max_width: f32,
    pub normalized_line_height: f32,
}

const DEFAULT_TEXT_CONTENT_SIZE: f32 = 0.01;

/// The 1px `marginRight` of `.paragraph-set` (frontend `shapes/text/styles.cljs`), which DOM
/// auto-width measurements include and Skia `max_intrinsic_width()` does not.
const PARAGRAPH_SET_MARGIN_RIGHT: f32 = 1.0;

/// Below this on-screen size, glyph rasterization costs more than the specks
/// it draws. The tile paints letter marks from the cached Skia layout instead.
/// Tiles are keyed by scale, so zooming in draws the real glyphs.
pub const TEXT_GLYPH_MIN_DEVICE_PX: f32 = 4.0;

impl TextContentSize {
    pub fn default() -> Self {
        Self {
            width: DEFAULT_TEXT_CONTENT_SIZE,
            height: DEFAULT_TEXT_CONTENT_SIZE,
            max_width: DEFAULT_TEXT_CONTENT_SIZE,
            normalized_line_height: 0.0,
        }
    }

    pub fn new_with_size(width: f32, height: f32) -> Self {
        Self {
            width,
            height,
            max_width: DEFAULT_TEXT_CONTENT_SIZE,
            normalized_line_height: 0.0,
        }
    }

    pub fn new_with_normalized_line_height(
        width: f32,
        height: f32,
        max_width: f32,
        normalized_line_height: f32,
    ) -> Self {
        Self {
            width,
            height,
            max_width,
            normalized_line_height,
        }
    }

    pub fn set_size(&mut self, width: f32, height: f32) {
        self.width = width;
        self.height = height;
    }

    pub fn copy_finite_size(
        &mut self,
        size: TextContentSize,
        default_height: f32,
        default_width: f32,
    ) {
        if f32::is_finite(size.width) {
            self.width = size.width;
        } else {
            self.width = default_width;
        }
        if f32::is_finite(size.max_width) {
            self.max_width = size.max_width;
        } else {
            self.max_width = default_width
        }
        if f32::is_finite(size.height) {
            self.height = size.height;
        } else {
            self.height = default_height;
        }
        if f32::is_finite(size.normalized_line_height) {
            self.normalized_line_height = size.normalized_line_height;
        }
    }
}

#[derive(Debug, Clone, Copy, Default)]
pub struct TextPositionWithAffinity {
    pub position_with_affinity: PositionWithAffinity,
    pub paragraph: usize,
    pub offset: usize,
}

impl PartialEq for TextPositionWithAffinity {
    fn eq(&self, other: &Self) -> bool {
        self.paragraph == other.paragraph && self.offset == other.offset
    }
}

impl TextPositionWithAffinity {
    pub fn new(
        position_with_affinity: PositionWithAffinity,
        paragraph: usize,
        offset: usize,
    ) -> Self {
        Self {
            position_with_affinity,
            paragraph,
            offset,
        }
    }

    pub fn empty() -> Self {
        Self {
            position_with_affinity: PositionWithAffinity {
                position: 0,
                affinity: Affinity::Downstream,
            },
            paragraph: 0,
            offset: 0,
        }
    }

    pub fn new_downstream_affinity(paragraph: usize, offset: usize) -> Self {
        Self {
            position_with_affinity: PositionWithAffinity {
                position: offset as i32,
                affinity: Affinity::Downstream,
            },
            paragraph,
            offset,
        }
    }

    pub fn new_upstream_affinity(paragraph: usize, offset: usize) -> Self {
        Self {
            position_with_affinity: PositionWithAffinity {
                position: offset as i32,
                affinity: Affinity::Upstream,
            },
            paragraph,
            offset,
        }
    }

    pub fn reset(&mut self) {
        self.position_with_affinity.position = 0;
        self.position_with_affinity.affinity = Affinity::Downstream;
        self.paragraph = 0;
        self.offset = 0;
    }
}

#[derive(Debug)]
pub struct TextContentLayoutResult(
    Vec<ParagraphBuilderGroup>,
    Vec<Vec<skia::textlayout::Paragraph>>,
    TextContentSize,
);

/// Cached extrect stored as offsets from the selrect origin,
/// keyed by the selrect dimensions (width, height) and vertical alignment
/// used to compute it.
#[derive(Debug, Clone, Copy)]
struct CachedExtrect {
    selrect_width: f32,
    selrect_height: f32,
    valign: u8,
    left: f32,
    top: f32,
    right: f32,
    bottom: f32,
}

#[derive(Debug)]
pub struct TextContentLayout {
    pub paragraph_builders: Vec<ParagraphBuilderGroup>,
    /// Shared across shape clones (e.g. modifier transforms) so rotation/pan
    /// can paint without rebuilding Skia layout. Cleared builders on clone are OK.
    pub paragraphs: Rc<Vec<Vec<skia::textlayout::Paragraph>>>,
    cached_extrect: Cell<Option<CachedExtrect>>,
    /// Flat frame and glyph clusters of a warped text, laid out from the
    /// origin.
    warp_frame: Option<WarpFrame>,
    glyph_clusters: Rc<Vec<GlyphCluster>>,
}

impl Default for TextContentLayout {
    fn default() -> Self {
        Self::new()
    }
}

impl Clone for TextContentLayout {
    fn clone(&self) -> Self {
        Self {
            paragraph_builders: vec![],
            paragraphs: Rc::clone(&self.paragraphs),
            cached_extrect: Cell::new(self.cached_extrect.get()),
            warp_frame: self.warp_frame,
            glyph_clusters: Rc::clone(&self.glyph_clusters),
        }
    }
}

impl PartialEq for TextContentLayout {
    fn eq(&self, _other: &Self) -> bool {
        true
    }
}

impl TextContentLayout {
    pub fn new() -> Self {
        Self {
            paragraph_builders: vec![],
            paragraphs: Rc::new(Vec::new()),
            cached_extrect: Cell::new(None),
            warp_frame: None,
            glyph_clusters: Rc::new(Vec::new()),
        }
    }

    pub fn set(
        &mut self,
        paragraph_builders: Vec<ParagraphBuilderGroup>,
        paragraphs: Vec<Vec<skia::textlayout::Paragraph>>,
    ) {
        self.paragraph_builders = paragraph_builders;
        self.paragraphs = Rc::new(paragraphs);
        self.cached_extrect.set(None);
        self.warp_frame = None;
        self.glyph_clusters = Rc::new(Vec::new());
    }

    pub fn clear(&mut self) {
        self.paragraph_builders.clear();
        self.paragraphs = Rc::new(Vec::new());
        self.cached_extrect.set(None);
        self.warp_frame = None;
        self.glyph_clusters = Rc::new(Vec::new());
    }

    pub fn needs_update(&self) -> bool {
        self.paragraphs.is_empty()
    }
}

// List bullet geometry, in font sizes, as Chrome draws a CSS disc marker
// (measured with Source Sans Pro).
pub const LIST_MARKER_RADIUS_FACTOR: f32 = 0.16;
pub const LIST_MARKER_MIN_RADIUS: f32 = 1.5;
/// Space between the bullet and the text box's start edge.
pub const LIST_MARKER_GAP_FACTOR: f32 = 0.33;
/// How far above the baseline the bullet's center sits.
pub const LIST_MARKER_CENTER_FACTOR: f32 = 0.32;

/// A list bullet, painted with the style of the first run on its line.
#[derive(Debug, Clone)]
pub struct ListMarker {
    pub paint: skia::Paint,
    pub center: Point,
    pub radius: f32,
}

impl ListMarker {
    pub fn rect(&self) -> Rect {
        Rect::new(
            self.center.x - self.radius,
            self.center.y - self.radius,
            self.center.x + self.radius,
            self.center.y + self.radius,
        )
    }
}

#[derive(Debug, Clone)]
pub struct TextDecorationSegment {
    #[allow(dead_code)]
    pub kind: skia::textlayout::TextDecoration,
    pub text_style: skia::textlayout::TextStyle,
    pub y: f32,
    pub thickness: f32,
    pub left: f32,
    pub width: f32,
}

impl TextDecorationSegment {
    /// The bar to paint, centered on `y`.
    pub fn rect(&self) -> Rect {
        Rect::new(
            self.left,
            self.y - self.thickness / 2.0,
            self.left + self.width,
            self.y + self.thickness / 2.0,
        )
    }
}

pub fn vertical_align_offset(container_h: f32, content_h: f32, valign: VerticalAlign) -> f32 {
    match valign {
        VerticalAlign::Center => (container_h - content_h) / 2.0,
        VerticalAlign::Bottom => container_h - content_h,
        _ => 0.0,
    }
}

fn intersects(paragraph: &skia_safe::textlayout::Paragraph, x: f32, y: f32) -> bool {
    if y < 0.0 || y > paragraph.height() {
        return false;
    }

    let pos = paragraph.get_glyph_position_at_coordinate((x, y));
    let idx = pos.position as usize;

    let rects =
        paragraph.get_rects_for_range(0..idx + 1, RectHeightStyle::Tight, RectWidthStyle::Tight);

    rects.iter().any(|r| r.rect.contains(&Point::new(x, y)))
}

fn paragraph_intersects<'a>(
    paragraphs: impl Iterator<Item = &'a skia::textlayout::Paragraph>,
    x_pos: f32,
    y_pos: f32,
) -> bool {
    paragraphs
        .scan(0.0_f32, |height, p| {
            let prev_height = *height;
            *height += p.height();
            Some((prev_height, p))
        })
        .any(|(height, p)| intersects(p, x_pos, y_pos - height))
}

// Performs a text auto layout without width limits.
// This should be the same as text_auto_layout.
pub fn build_paragraphs_from_paragraph_builders(
    paragraph_builders: &mut [ParagraphBuilderGroup],
    width: f32,
    unwrapped: bool,
) -> Vec<Vec<skia::textlayout::Paragraph>> {
    let paragraphs = paragraph_builders
        .iter_mut()
        .map(|builders| {
            builders
                .iter_mut()
                .map(|builder| {
                    let mut paragraph = builder.build();
                    layout_paragraph(&mut paragraph, width, unwrapped);
                    paragraph
                })
                .collect()
        })
        .collect();
    paragraphs
}

/// Lays out `paragraph` at `width`. With `unwrapped`, a paragraph wider
/// than `width` stays on one line and overflows it.
pub fn layout_paragraph(paragraph: &mut skia::textlayout::Paragraph, width: f32, unwrapped: bool) {
    paragraph.layout(width);
    if unwrapped && paragraph.max_intrinsic_width() > width {
        paragraph.layout(paragraph.max_intrinsic_width().ceil() + 1.0);
    }
}

/// Calculate the normalized line height from paragraph builders
pub fn calculate_normalized_line_height(
    paragraph_builders: &mut [ParagraphBuilderGroup],
    width: f32,
) -> f32 {
    let mut normalized_line_height = 0.0;
    for paragraph_builder_group in paragraph_builders.iter_mut() {
        for paragraph_builder in paragraph_builder_group.iter_mut() {
            let mut paragraph = paragraph_builder.build();
            paragraph.layout(width);
            let baseline = paragraph.ideographic_baseline();
            if baseline > normalized_line_height {
                normalized_line_height = baseline;
            }
        }
    }
    normalized_line_height
}

#[derive(Debug, Clone)]
pub struct TextContent {
    pub paragraphs: Vec<Paragraph>,
    pub bounds: Rect,
    pub grow_type: GrowType,
    pub size: TextContentSize,
    pub layout: TextContentLayout,
    content_version: u64,
    layout_version: u64,
    layout_width: Option<f32>,
    /// The parent layout sizes the width with Fill: auto-width lines are laid
    /// out at the box width, so alignment and direction act inside the box.
    fill_width: bool,
    /// Canvas origin used when absolute fill shaders (image/gradient) were baked
    /// into cached Skia paragraphs. Kept across move clones so paint can
    /// translate glyphs + shaders together. See `cached_layout_paint_offset`.
    layout_paint_origin: Option<Point>,
    /// Box size the gradient and image shaders were built for. They are relative
    /// to the whole box, so a new size must rebuild them.
    layout_paint_size: Option<(f32, f32)>,
    trailing_space_anchors: RefCell<Option<TrailingSpaceAnchors>>,
    /// Maps the flat layout onto a curve or another shape when set.
    warp: Option<TextWarp>,
    /// Bumped when the warp changes other than by a move.
    warp_version: u64,
    bent_glyphs: RefCell<BentGlyphs>,
}

/// Which paragraphs get a trailing space anchor, for one content version and width.
#[derive(Debug, Clone)]
struct TrailingSpaceAnchors {
    content_version: u64,
    width: f32,
    anchored: Rc<Vec<bool>>,
}

impl PartialEq for TextContent {
    fn eq(&self, other: &Self) -> bool {
        self.paragraphs == other.paragraphs
            && self.bounds == other.bounds
            && self.grow_type == other.grow_type
            && self.size == other.size
            && self.layout == other.layout
    }
}

impl TextContent {
    pub fn new(bounds: Rect, grow_type: GrowType) -> Self {
        Self {
            paragraphs: Vec::new(),
            bounds,
            grow_type,
            size: TextContentSize::default(),
            layout: TextContentLayout::new(),
            content_version: 0,
            layout_version: 0,
            layout_width: None,
            fill_width: false,
            layout_paint_origin: None,
            layout_paint_size: None,
            trailing_space_anchors: RefCell::new(None),
            warp: None,
            warp_version: 0,
            bent_glyphs: RefCell::new(BentGlyphs::default()),
        }
    }

    pub fn new_bounds(&self, bounds: Rect) -> Self {
        let paragraphs = self.paragraphs.clone();
        let grow_type = self.grow_type;
        Self {
            paragraphs,
            bounds,
            grow_type,
            size: TextContentSize::new_with_size(bounds.width(), bounds.height()),
            layout: TextContentLayout::new(),
            content_version: 0,
            layout_version: 0,
            layout_width: None,
            fill_width: self.fill_width,
            layout_paint_origin: None,
            layout_paint_size: None,
            trailing_space_anchors: RefCell::new(None),
            warp: self.warp.clone(),
            warp_version: self.warp_version,
            bent_glyphs: RefCell::new(BentGlyphs::default()),
        }
    }

    pub fn bounds(&self) -> Rect {
        self.bounds
    }

    /// Box that fill and stroke shaders cover for a text in `rect`. Text on
    /// a curve is laid out flat at the curve's length, so its shaders span
    /// that length and bend with the glyphs.
    pub fn paint_rect(&self, rect: Rect) -> Rect {
        match self.warp.as_ref().and_then(TextWarp::layout_width) {
            Some(width) => Rect::from_xywh(rect.left(), rect.top(), width, rect.height()),
            None => rect,
        }
    }

    /// Anchor used when painting from the layout cache. Absolute image/gradient
    /// shaders were built in this coordinate space; paint glyphs here and apply
    /// [`cached_layout_paint_offset`] on the canvas so both move together.
    pub fn cached_layout_paint_anchor(&self, selrect: &Rect) -> Point {
        self.layout_paint_origin
            .unwrap_or_else(|| Point::new(selrect.x(), selrect.y()))
    }

    /// Canvas translation from the baked paint origin to the current selrect.
    /// Zero when there is no recorded origin (fall back to painting at selrect).
    pub fn cached_layout_paint_offset(&self, selrect: &Rect) -> Point {
        match self.layout_paint_origin {
            Some(origin) => Point::new(selrect.x() - origin.x, selrect.y() - origin.y),
            None => Point::new(0.0, 0.0),
        }
    }

    /// Text content for paint when [`Rect`] size may differ from stored bounds
    /// (e.g. modifier transform). Reuses `self` when width/height match; otherwise
    /// clones paragraphs into a rebound copy with an empty layout cache.
    pub fn paint_content_for_selrect<'a>(&'a self, selrect: Rect) -> Cow<'a, Self> {
        let stored_bounds = self.bounds();
        if (stored_bounds.width() - selrect.width()).abs() < 0.01
            && (stored_bounds.height() - selrect.height()).abs() < 0.01
        {
            Cow::Borrowed(self)
        } else {
            Cow::Owned(self.new_bounds(selrect))
        }
    }

    pub fn set_xywh(&mut self, x: f32, y: f32, w: f32, h: f32) {
        self.bounds = Rect::from_xywh(x, y, w, h);
    }

    /// Largest span size, in design pixels. `0` when the text has no spans.
    pub fn max_font_size(&self) -> f32 {
        let mut max_size = 0.0;
        for paragraph in &self.paragraphs {
            for span in paragraph.children() {
                if span.font_size > max_size {
                    max_size = span.font_size;
                }
            }
        }
        max_size
    }

    /// True when letters at `scale` (zoom × dpr) are still large enough to paint.
    pub fn glyphs_visible_at_scale(&self, scale: f32) -> bool {
        self.max_font_size() * scale >= TEXT_GLYPH_MIN_DEVICE_PX
    }

    /// True when every span fill is solid. Gradients and images keep the glyph
    /// path — a single mark color cannot stand in for them.
    pub fn overview_fills_are_solid(&self) -> bool {
        self.paragraphs
            .iter()
            .flat_map(|p| p.children())
            .all(|span| {
                !span.fills.is_empty()
                    && span
                        .fills
                        .iter()
                        .all(|fill| matches!(fill, shapes::Fill::Solid(_)))
            })
    }

    /// Letter marks from the cached Skia paragraphs. `None` when there is no
    /// usable layout yet — the caller must paint real glyphs (and fill the
    /// cache). Each mark keeps the topmost solid color of its span.
    pub fn overview_runs(
        &self,
        selrect: &Rect,
        valign: VerticalAlign,
    ) -> Option<Vec<(Rect, skia::Color)>> {
        if selrect.width() <= 0.0 || selrect.height() <= 0.0 {
            return Some(Vec::new());
        }
        if self.layout.needs_update() || self.layout_version != self.content_version {
            return None;
        }

        let paragraphs = &self.layout.paragraphs;
        let total_height: f32 = paragraphs
            .iter()
            .filter_map(|group| group.first())
            .map(|p| p.height())
            .sum();
        let vertical_offset = vertical_align_offset(selrect.height(), total_height, valign);
        let origin_x = selrect.x();
        let mut y_accum = selrect.y() + vertical_offset;
        let mut runs = Vec::new();

        for (index, group) in paragraphs.iter().enumerate() {
            let Some(skia_para) = group.first() else {
                continue;
            };
            let Some(model_para) = self.paragraphs.get(index) else {
                continue;
            };

            // UTF-16 offsets → grapheme [start, end) and span color.
            let mut graphemes = Vec::new();
            let mut utf16 = 0usize;
            for span in model_para.children() {
                let color = span.overview_color()?;
                for grapheme in span.text.graphemes(true) {
                    let len = grapheme.encode_utf16().count();
                    let start = utf16;
                    utf16 += len;
                    if !grapheme.chars().all(char::is_whitespace) {
                        graphemes.push((start, utf16, color));
                    }
                }
            }

            for line in skia_para.get_line_metrics() {
                for &(start, end, color) in &graphemes {
                    if start < line.start_index || start >= line.end_excluding_whitespaces {
                        continue;
                    }
                    let rects = skia_para.get_rects_for_range(
                        start..end.min(line.end_index),
                        RectHeightStyle::Tight,
                        RectWidthStyle::Tight,
                    );
                    let Some(first) = rects.first() else {
                        continue;
                    };
                    let mut box_rect = first.rect;
                    for next in rects.iter().skip(1) {
                        box_rect.join(next.rect);
                    }
                    if box_rect.width() < 0.05 && box_rect.height() < 0.05 {
                        continue;
                    }
                    let ink_w = (box_rect.width() * OVERVIEW_MARK_RATIO).max(0.4);
                    let ink_h = (box_rect.height() * OVERVIEW_INK_RATIO).max(0.4);
                    let ink_x = origin_x + box_rect.left + (box_rect.width() - ink_w) * 0.5;
                    let ink_y = y_accum + box_rect.top + (box_rect.height() - ink_h) * 0.5;
                    runs.push((Rect::from_xywh(ink_x, ink_y, ink_w, ink_h), color));
                }
            }
            y_accum += skia_para.height();
        }
        Some(runs)
    }

    /// Distinct font families referenced by this content's spans, in first-seen
    /// order.
    pub fn font_families(&self) -> Vec<FontFamily> {
        let mut seen: Vec<FontFamily> = Vec::new();
        for paragraph in &self.paragraphs {
            for span in paragraph.children() {
                if !seen.contains(&span.font_family) {
                    seen.push(span.font_family);
                }
            }
        }
        seen
    }

    pub fn add_paragraph(&mut self, mut paragraph: Paragraph) {
        let index = self.paragraphs.len() as u32;
        paragraph.set_span_positions(index);
        self.paragraphs.push(paragraph);
        self.content_version = self.content_version.wrapping_add(1);
    }

    pub fn reset_span_positions(&mut self) {
        for (index, paragraph) in self.paragraphs.iter_mut().enumerate() {
            paragraph.set_span_positions(index as u32);
        }
    }

    pub fn paragraphs(&self) -> &[Paragraph] {
        &self.paragraphs
    }

    pub fn has_non_ascii(&self) -> bool {
        self.paragraphs
            .iter()
            .flat_map(|p| p.children())
            .any(|span| !span.text.is_ascii())
    }

    pub fn paragraphs_mut(&mut self) -> &mut Vec<Paragraph> {
        self.content_version = self.content_version.wrapping_add(1);
        &mut self.paragraphs
    }

    pub fn width(&self) -> f32 {
        self.size.width
    }

    pub fn normalized_line_height(&self) -> f32 {
        self.size.normalized_line_height
    }

    pub fn grow_type(&self) -> GrowType {
        self.grow_type
    }

    pub fn set_grow_type(&mut self, grow_type: GrowType) {
        if self.grow_type != grow_type {
            self.grow_type = grow_type;
            self.content_version = self.content_version.wrapping_add(1);
        }
    }

    pub fn set_fill_width(&mut self, fill_width: bool) {
        if self.fill_width != fill_width {
            self.fill_width = fill_width;
            self.content_version = self.content_version.wrapping_add(1);
        }
    }

    /// Width auto-width lines are laid out at in a box of `box_width`.
    fn auto_width_line_width(&self, content_width: f32, box_width: f32) -> f32 {
        if self.fill_width {
            content_width.max(box_width)
        } else {
            content_width
        }
    }

    /// True when the cached auto-width layout was built for a box of `box_width`.
    fn auto_width_layout_matches(&self, box_width: f32) -> bool {
        if !self.fill_width {
            return true;
        }
        let content_width = self.size.width - PARAGRAPH_SET_MARGIN_RIGHT;
        let line_width = self.auto_width_line_width(content_width, box_width);
        self.layout_width
            .is_some_and(|w| (w - line_width).abs() < f32::EPSILON)
    }

    /// Compute a tight text rect from laid-out Skia paragraphs using glyph
    /// metrics (fm.top for overshoot, line descent for bottom, line left/width
    /// for horizontal extent).
    fn rect_from_paragraphs(&self, selrect: &Rect, valign: VerticalAlign) -> Option<Rect> {
        let paragraphs = &self.layout.paragraphs;
        let x = selrect.x();
        let base_y = selrect.y();

        let total_height: f32 = paragraphs
            .iter()
            .filter_map(|group| group.first())
            .map(|p| p.height())
            .sum();

        let vertical_offset = vertical_align_offset(selrect.height(), total_height, valign);

        let mut min_x = f32::MAX;
        let mut min_y = f32::MAX;
        let mut max_x = f32::MIN;
        let mut max_y = f32::MIN;
        let mut has_lines = false;
        let mut y_accum = base_y + vertical_offset;

        for group in paragraphs.iter() {
            if let Some(paragraph) = group.first() {
                let line_metrics = paragraph.get_line_metrics();
                for line in &line_metrics {
                    let line_baseline = y_accum + line.baseline as f32;

                    // Use per-glyph fm.top for tighter vertical bounds when
                    // available; fall back to line-level ascent for empty lines
                    // (where get_style_metrics returns nothing).
                    let style_metrics = line.get_style_metrics(line.start_index..line.end_index);
                    if style_metrics.is_empty() {
                        min_y = min_y.min(line_baseline - line.ascent as f32);
                    } else {
                        for (_start, style_metric) in &style_metrics {
                            let fm = &style_metric.font_metrics;
                            min_y = min_y.min(line_baseline + fm.top);
                        }
                    }

                    // Bottom uses line-level descent (includes descender space
                    // for the whole line, not just present glyphs).
                    max_y = max_y.max(line_baseline + line.descent as f32);
                    min_x = min_x.min(x + line.left as f32);
                    max_x = max_x.max(x + line.left as f32 + line.width as f32);

                    // line.width drops trailing spaces, which some fonts paint.
                    for text_box in paragraph.get_rects_for_range(
                        line.start_index..line.end_index,
                        RectHeightStyle::Tight,
                        RectWidthStyle::Tight,
                    ) {
                        min_x = min_x.min(x + text_box.rect.left);
                        max_x = max_x.max(x + text_box.rect.right);
                    }
                    has_lines = true;
                }
                y_accum += paragraph.height();
            }
        }

        if !has_lines {
            return None;
        }

        let mut rect = Rect::from_ltrb(min_x, min_y, max_x, max_y);
        if let Some(markers) = self.list_markers_rect(selrect, valign) {
            rect.join(markers);
        }
        Some(rect)
    }

    /// Top of the first laid-out paragraph, vertical alignment included.
    fn paragraphs_top(&self, selrect: &Rect, valign: VerticalAlign) -> f32 {
        let total_height: f32 = self
            .layout
            .paragraphs
            .iter()
            .filter_map(|group| group.first())
            .map(|p| p.height())
            .sum();
        selrect.y() + vertical_align_offset(selrect.height(), total_height, valign)
    }

    /// The warp framed for the cached layout in `selrect`, with its anchor.
    fn framed_warp(
        &self,
        selrect: &Rect,
        valign: VerticalAlign,
    ) -> Option<(Cow<'_, TextWarp>, Point)> {
        let warp = self.warp.as_ref()?;
        let frame = self.layout.warp_frame?.at(Point::new(
            selrect.x(),
            self.paragraphs_top(selrect, valign),
        ));
        Some((warp.framed(frame.flat_box), frame.anchor))
    }

    /// Warp, anchor and selrect origin of a warped text laid out for `shape`.
    fn warp_frame(&self, shape: &Shape) -> Option<(Cow<'_, TextWarp>, Point, Point)> {
        let selrect = shape.selrect();
        let (warp, anchor) = self.framed_warp(&selrect, shape.vertical_align())?;
        Some((warp, anchor, Point::new(selrect.x(), selrect.y())))
    }

    /// Outline of a flat shape-local `rect` (vertical alignment included)
    /// once bent, shape-local. `None` when the text is not warped.
    pub fn bend_local_rect(&self, shape: &Shape, rect: Rect) -> Option<skia::Path> {
        let (warp, anchor, origin) = self.warp_frame(shape)?;
        let flat = skia::Path::rect(
            rect.with_offset((origin.x - anchor.x, origin.y - anchor.y)),
            None,
        );
        Some(
            warp.warp_path(&flat, DEFAULT_TOLERANCE)
                .with_offset((-origin.x, -origin.y)),
        )
    }

    /// A flat shape-local point once bent, shape-local.
    pub fn bend_local_point(&self, shape: &Shape, point: Point) -> Point {
        match self.warp_frame(shape) {
            Some((warp, anchor, origin)) => warp.map_point(point + origin - anchor) - origin,
            None => point,
        }
    }

    /// Caret position under an editor point. Warped text takes selrect-local
    /// points on the bent glyphs; flat text takes the editor's own convention
    /// (see [`Self::get_caret_position_from_shape_coords`]).
    pub fn get_caret_position_from_editor_coords(
        &self,
        shape: &Shape,
        point: &Point,
    ) -> Option<TextPositionWithAffinity> {
        let Some((warp, anchor, origin)) = self.warp_frame(shape) else {
            return self.get_caret_position_from_shape_coords(point);
        };
        let flat = warp.invert_point(*point + origin)? + anchor;
        let top = self.paragraphs_top(&shape.selrect(), shape.vertical_align());
        self.get_caret_position_from_shape_coords(&Point::new(flat.x - origin.x, flat.y - top))
    }

    /// Bounds of the glyphs as they are painted through the warp.
    fn warped_glyphs_rect(&self) -> Option<Rect> {
        warped_clusters_bounds(
            &self.layout.glyph_clusters,
            &self.layout.warp_frame?,
            self.warp.as_ref()?,
        )
    }

    fn warped_rect(&self, shape: &Shape, selrect: &Rect) -> Rect {
        let layout_matches_container = self
            .layout_width
            .is_some_and(|w| w.ceil() == self.get_width(selrect.width()).ceil());
        if !self.layout.paragraphs.is_empty() && layout_matches_container {
            self.warped_glyphs_rect()
        } else {
            let mut text_content = self.clone();
            text_content.update_layout(shape.selrect);
            text_content.warped_glyphs_rect()
        }
        .unwrap_or(*selrect)
    }

    /// Union of the list bullets, which hang outside the text box.
    fn list_markers_rect(&self, selrect: &Rect, valign: VerticalAlign) -> Option<Rect> {
        let paragraphs = &self.layout.paragraphs;
        let total_height: f32 = paragraphs
            .iter()
            .filter_map(|group| group.first())
            .map(|p| p.height())
            .sum();
        let top = selrect.y() + vertical_align_offset(selrect.height(), total_height, valign);

        list_markers(
            paragraphs.iter().map(|group| group.first()),
            self.paragraphs(),
            selrect.x(),
            top,
            self.get_width(selrect.width()),
        )
        .iter()
        .map(ListMarker::rect)
        .reduce(|mut rect, marker_rect| {
            rect.join(marker_rect);
            rect
        })
    }

    fn compute_and_cache_extrect(
        &self,
        shape: &Shape,
        selrect: &Rect,
        valign: VerticalAlign,
    ) -> Rect {
        // AutoWidth paragraphs are laid out with f32::MAX, so line metrics
        // (line.left) reflect alignment within that huge width and are
        // unusable for tight bounds.  Fall back to content_rect.
        if self.grow_type() == GrowType::AutoWidth {
            let mut rect = self.content_rect(selrect, valign);
            if let Some(markers) = self.list_markers_rect(selrect, valign) {
                rect.join(markers);
            }
            return rect;
        }

        let layout_matches_container = self
            .layout_width
            .is_some_and(|w| w.ceil() == self.get_width(selrect.width()).ceil());

        let tight = if !self.layout.paragraphs.is_empty() && layout_matches_container {
            self.rect_from_paragraphs(selrect, valign)
        } else {
            let mut text_content = self.clone();
            text_content.update_layout(shape.selrect);
            text_content.rect_from_paragraphs(selrect, valign)
        }
        .unwrap_or_else(|| self.content_rect(selrect, valign));

        // Cache as offsets from selrect origin so it's position-independent.
        let sx = selrect.x();
        let sy = selrect.y();
        self.layout.cached_extrect.set(Some(CachedExtrect {
            selrect_width: selrect.width(),
            selrect_height: selrect.height(),
            valign: valign as u8,
            left: tight.left() - sx,
            top: tight.top() - sy,
            right: tight.right() - sx,
            bottom: tight.bottom() - sy,
        }));

        tight
    }

    pub fn calculate_bounds(&self, shape: &Shape, apply_transform: bool) -> Bounds {
        let transform = &shape.transform;
        let center = &shape.center();
        let selrect = shape.selrect();
        let valign = shape.vertical_align();
        let sw = selrect.width();
        let sh = selrect.height();
        let sx = selrect.x();
        let sy = selrect.y();

        // Try the cache first: if dimensions and valign match, just apply position offset.
        // Warped bounds depend on the curve too, so they skip the cache.
        let text_rect = if self.warp.is_some() {
            self.warped_rect(shape, &selrect)
        } else if let Some(cached) = self.layout.cached_extrect.get() {
            if (cached.selrect_width - sw).abs() < 0.1
                && (cached.selrect_height - sh).abs() < 0.1
                && cached.valign == valign as u8
            {
                Rect::from_ltrb(
                    sx + cached.left,
                    sy + cached.top,
                    sx + cached.right,
                    sy + cached.bottom,
                )
            } else {
                self.compute_and_cache_extrect(shape, &selrect, valign)
            }
        } else {
            self.compute_and_cache_extrect(shape, &selrect, valign)
        };

        let mut bounds = Bounds::new(
            Point::new(text_rect.x(), text_rect.y()),
            Point::new(text_rect.x() + text_rect.width(), text_rect.y()),
            Point::new(
                text_rect.x() + text_rect.width(),
                text_rect.y() + text_rect.height(),
            ),
            Point::new(text_rect.x(), text_rect.y() + text_rect.height()),
        );

        if apply_transform && !transform.is_identity() {
            let mut matrix = *transform;
            matrix.post_translate(*center);
            matrix.pre_translate(-*center);
            bounds.transform_mut(&matrix);
        }

        bounds
    }

    pub fn content_rect(&self, selrect: &Rect, valign: VerticalAlign) -> Rect {
        let x = selrect.x();
        let mut y = selrect.y();

        let auto_width = self.grow_type() == GrowType::AutoWidth;
        let width = if auto_width {
            self.get_width(selrect.width())
        } else {
            selrect.width()
        };

        let height = if !auto_width && self.size.width.round() != width.round() {
            self.get_height(width)
        } else {
            self.size.height
        };

        let offset_y = vertical_align_offset(selrect.height(), height, valign);
        y += offset_y;

        Rect::from_xywh(x, y, width, height)
    }

    pub fn transform(&mut self, transform: &Matrix) {
        let left = self.bounds.left();
        let right = self.bounds.right();
        let top = self.bounds.top();
        let bottom = self.bounds.bottom();
        let p1 = transform.map_point(skia::Point::new(left, top));
        let p2 = transform.map_point(skia::Point::new(right, bottom));
        self.bounds = Rect::from_ltrb(p1.x, p1.y, p2.x, p2.y);
    }

    /// Moves the warp by `transform`, in the text's unrotated selrect space.
    pub fn transform_warp(&mut self, transform: &Matrix) {
        let Some(warp) = &mut self.warp else {
            return;
        };
        warp.transform(transform);
        if crate::math::is_move_only_matrix(transform) {
            self.bent_glyphs.get_mut().translate(skia::Vector::new(
                transform.translate_x(),
                transform.translate_y(),
            ));
        } else {
            self.warp_version = self.warp_version.wrapping_add(1);
        }
    }

    /// Bent glyph outlines kept between paints.
    pub fn bent_glyphs(&self) -> std::cell::RefMut<'_, BentGlyphs> {
        self.bent_glyphs.borrow_mut()
    }

    /// Changes when the painted geometry of a warped text changes.
    pub fn warp_cache_version(&self) -> u64 {
        self.content_version ^ self.warp_version.rotate_left(32)
    }

    pub fn warp(&self) -> Option<&TextWarp> {
        self.warp.as_ref()
    }

    pub fn set_warp(&mut self, warp: Option<TextWarp>) {
        self.warp = warp;
        self.warp_version = self.warp_version.wrapping_add(1);
        self.content_version = self.content_version.wrapping_add(1);
    }

    pub fn get_caret_position_from_shape_coords(
        &self,
        point: &Point,
    ) -> Option<TextPositionWithAffinity> {
        let mut offset_y = 0.0;
        let layout_paragraphs = self.layout.paragraphs.iter().flatten();

        for (paragraph_index, layout_paragraph) in layout_paragraphs.enumerate() {
            let start_y = offset_y;
            let end_y = offset_y + layout_paragraph.height();

            // We only test against paragraphs that can contain the current y
            // coordinate. Use >= for start and handle zero-height paragraphs.
            let paragraph_height = layout_paragraph.height();
            let matches = if paragraph_height > 0.0 {
                point.y >= start_y && point.y < end_y
            } else {
                // For zero-height paragraphs (empty lines), match if we're at the start position
                point.y >= start_y && point.y <= start_y + 1.0
            };

            if matches {
                // Skia's get_glyph_position_at_coordinate expects coordinates relative to
                // the paragraph's top-left. For multi-paragraph or wrapped text, each
                // paragraph has its own origin; subtract start_y so we pass paragraph-local coords.
                let para_pt = Point::new(point.x, point.y - start_y);
                let position_with_affinity =
                    layout_paragraph.get_glyph_position_at_coordinate((para_pt.x, para_pt.y));
                if let Some(paragraph) = self.paragraphs().get(paragraph_index) {
                    // Skia reports UTF-16 code units, the model counts characters.
                    let offset =
                        paragraph.utf16_offset_to_char(position_with_affinity.position as usize);

                    return Some(TextPositionWithAffinity::new(
                        position_with_affinity,
                        paragraph_index,
                        offset,
                    ));
                }
            }
            offset_y += layout_paragraph.height();
        }

        // Handle completely empty text shapes: if there are no paragraphs or all paragraphs
        // are empty, and the click is within the text shape bounds, return a default position
        if (self.paragraphs().is_empty() || self.layout.paragraphs.is_empty())
            && self.bounds.contains(*point)
        {
            // Create a default position at the start of the text
            use skia_safe::textlayout::Affinity;
            let default_position = PositionWithAffinity {
                position: 0,
                affinity: Affinity::Downstream,
            };
            return Some(TextPositionWithAffinity::new(
                default_position,
                0, // paragraph 0
                0, // offset 0
            ));
        }

        None
    }

    /// Builds the ParagraphBuilders necessary to render
    /// this text.
    pub fn paragraph_builder_group_from_text(
        &self,
        use_shadow: Option<bool>,
    ) -> Vec<ParagraphBuilderGroup> {
        self.paragraph_builders(use_shadow, false, None, None, None, None)
    }

    /// Creates paragraph builders with always-opaque paint (BLACK @ alpha 255).
    /// Used as a clip mask for inner stroke rendering.
    pub fn paragraph_builder_group_opaque(&self) -> Vec<ParagraphBuilderGroup> {
        self.paragraph_builders(None, true, None, None, None, None)
    }

    /// Maximum number of stacked fills across every span in this text block.
    pub fn max_fill_layers(&self) -> usize {
        self.paragraphs()
            .iter()
            .flat_map(|p| p.children())
            .map(|s| s.fills.len())
            .max()
            .unwrap_or(0)
    }

    /// Builds paragraph builders that paint a single fill layer per span for SVG
    /// export. `layer_from_bottom` is 0 for the bottommost fill (fills[last]).
    pub fn paragraph_builder_group_for_fill_layer(
        &self,
        layer_from_bottom: usize,
    ) -> Vec<ParagraphBuilderGroup> {
        self.paragraph_builders(None, false, None, Some(layer_from_bottom), None, None)
    }

    /// Like [`paragraph_builder_group_for_fill_layer`], but spans whose fill at
    /// this layer is an image in `skip_image_ids` get transparent paint (those
    /// fills are re-emitted as linked SVG `<image>` elements).
    pub fn paragraph_builder_group_for_fill_layer_skipping_images(
        &self,
        layer_from_bottom: usize,
        skip_image_ids: &HashSet<Uuid>,
    ) -> Vec<ParagraphBuilderGroup> {
        self.paragraph_builders(
            None,
            false,
            None,
            Some(layer_from_bottom),
            None,
            Some(skip_image_ids),
        )
    }

    /// Opaque black glyphs only for spans whose fill at `layer_from_bottom` is
    /// `image_fill` — used as an SVG `<clipPath>` for linked image fills.
    pub fn paragraph_builder_group_opaque_for_image_layer(
        &self,
        layer_from_bottom: usize,
        image_fill: &shapes::ImageFill,
    ) -> Vec<ParagraphBuilderGroup> {
        self.paragraph_builders(
            None,
            false,
            None,
            None,
            Some((layer_from_bottom, image_fill)),
            None,
        )
    }

    fn paragraph_builders(
        &self,
        use_shadow: Option<bool>,
        opaque: bool,
        align_override: Option<skia::textlayout::TextAlign>,
        fill_layer: Option<usize>,
        opaque_image_layer: Option<(usize, &shapes::ImageFill)>,
        skip_image_ids: Option<&HashSet<Uuid>>,
    ) -> Vec<ParagraphBuilderGroup> {
        let fonts = get_font_collection();
        let fallback_fonts = get_fallback_fonts();
        let anchors = self.trailing_space_anchors();
        let paint_rect = self.paint_rect(self.bounds());
        let mut paragraph_group = Vec::new();

        for (index, paragraph) in self.paragraphs().iter().enumerate() {
            let mut paragraph_style = paragraph.paragraph_to_style();
            if let Some(align) = align_override {
                paragraph_style.set_text_align(align);
            }
            let mut builder = ParagraphBuilder::new(&paragraph_style, fonts);
            let mut has_text = false;
            for span in paragraph.children() {
                let text: String = span.apply_text_transform();
                if !text.is_empty() {
                    has_text = true;
                }
                push_text_with_presentation_styles(
                    &mut builder,
                    &text,
                    span,
                    fallback_fonts,
                    || {
                        if let Some((layer, image_fill)) = opaque_image_layer {
                            let mut style = span.to_style(
                                &paint_rect,
                                fallback_fonts,
                                false,
                                paragraph.line_height(),
                            );
                            let mut paint = paint::Paint::default();
                            match span.fills_from_bottom(layer) {
                                Some(shapes::Fill::Image(img)) if img == image_fill => {
                                    paint.set_color(skia::Color::BLACK);
                                    paint.set_alpha(255);
                                }
                                _ => {
                                    paint.set_color(skia::Color::TRANSPARENT);
                                }
                            }
                            style.set_foreground_paint(&paint);
                            style
                        } else if let (Some(layer), Some(skip)) = (fill_layer, skip_image_ids) {
                            let skip_span = matches!(
                                span.fills_from_bottom(layer),
                                Some(shapes::Fill::Image(img)) if skip.contains(&img.id())
                            );
                            if skip_span {
                                let mut style = span.to_style(
                                    &paint_rect,
                                    fallback_fonts,
                                    false,
                                    paragraph.line_height(),
                                );
                                let mut paint = paint::Paint::default();
                                paint.set_color(skia::Color::TRANSPARENT);
                                style.set_foreground_paint(&paint);
                                style
                            } else {
                                let remove_alpha = opaque
                                    || (use_shadow.unwrap_or(false) && !span.is_transparent());
                                span.to_style_with_paint(
                                    &paint_rect,
                                    fallback_fonts,
                                    remove_alpha,
                                    paragraph.line_height(),
                                    fill_layer,
                                )
                            }
                        } else {
                            let remove_alpha =
                                opaque || (use_shadow.unwrap_or(false) && !span.is_transparent());
                            span.to_style_with_paint(
                                &paint_rect,
                                fallback_fonts,
                                remove_alpha,
                                paragraph.line_height(),
                                fill_layer,
                            )
                        }
                    },
                );
            }
            if !has_text {
                builder.add_text(" ");
            }
            if anchors.get(index).copied().unwrap_or(false) {
                add_trailing_space_anchor(&mut builder);
            }
            paragraph_group.push(vec![builder]);
        }

        paragraph_group
    }

    /// Per paragraph, whether its builders end with [`add_trailing_space_anchor`].
    ///
    /// Only paragraphs ending in whitespace get one, unless the anchor would wrap onto a
    /// line of its own, which would add an empty line.
    pub fn trailing_space_anchors(&self) -> Rc<Vec<bool>> {
        let width = if self.grow_type() == GrowType::AutoWidth {
            f32::MAX
        } else {
            self.bounds.width()
        };
        if let Some(cached) = self.trailing_space_anchors.borrow().as_ref() {
            if cached.content_version == self.content_version
                && cached.width == width
                && cached.anchored.len() == self.paragraphs.len()
            {
                return Rc::clone(&cached.anchored);
            }
        }
        let anchored: Rc<Vec<bool>> = Rc::new(
            self.paragraphs
                .iter()
                .map(|paragraph| {
                    ends_with_trailing_space(paragraph)
                        && (width == f32::MAX || self.anchor_shares_last_line(paragraph, width))
                })
                .collect(),
        );
        *self.trailing_space_anchors.borrow_mut() = Some(TrailingSpaceAnchors {
            content_version: self.content_version,
            width,
            anchored: Rc::clone(&anchored),
        });
        anchored
    }

    /// Whether an anchored `paragraph` laid out at `width` keeps the anchor next to text.
    fn anchor_shares_last_line(&self, paragraph: &Paragraph, width: f32) -> bool {
        let fallback_fonts = get_fallback_fonts();
        let mut builder =
            ParagraphBuilder::new(&paragraph.paragraph_to_style(), get_font_collection());
        let mut text_len = 0;
        for span in paragraph.children() {
            let style = span.to_style(
                &self.bounds(),
                fallback_fonts,
                false,
                paragraph.line_height(),
            );
            let text = span.apply_text_transform();
            text_len += text.encode_utf16().count();
            builder.push_style(&style);
            add_text_with_tabs(&mut builder, &text, span.font_size);
        }
        add_trailing_space_anchor(&mut builder);
        let mut probe = builder.build();
        probe.layout(width);
        probe
            .get_line_metrics()
            .last()
            .is_some_and(|line| line.start_index < text_len)
    }

    /// Performs an Auto Width text layout.
    fn text_layout_auto_width(&self) -> TextContentLayoutResult {
        // Left-aligned MAX-width pass. max_intrinsic_width() keeps trailing spaces;
        // longest_line() drops them.
        let mut measure_builders = self.paragraph_builders(
            None,
            false,
            Some(skia::textlayout::TextAlign::Left),
            None,
            None,
            None,
        );

        let normalized_line_height =
            calculate_normalized_line_height(&mut measure_builders, f32::MAX);

        let measure_paragraphs =
            build_paragraphs_from_paragraph_builders(&mut measure_builders, f32::MAX, false);

        let content_width = measure_paragraphs
            .iter()
            .flatten()
            .fold(0.0_f32, |auto_width, paragraph| {
                f32::max(paragraph.max_intrinsic_width(), auto_width)
            })
            .ceil();

        // Re-layout at the intrinsic width (without the HTML margin slack), or
        // at the box width when a layout fills it.
        let line_width = self.auto_width_line_width(content_width, self.bounds.width());
        let mut paragraph_builders = self.paragraph_builder_group_from_text(None);
        let paragraphs =
            build_paragraphs_from_paragraph_builders(&mut paragraph_builders, line_width, false);
        let height = paragraphs
            .iter()
            .flatten()
            .fold(0.0_f32, |auto_height, paragraph| {
                auto_height + paragraph.height()
            });

        let reported_width = content_width + PARAGRAPH_SET_MARGIN_RIGHT;
        let size = TextContentSize::new_with_normalized_line_height(
            reported_width,
            height.ceil(),
            reported_width,
            normalized_line_height,
        );
        TextContentLayoutResult(paragraph_builders, paragraphs, size)
    }

    /// Private function that performs
    /// Performs an Auto Height text layout.
    fn text_layout_auto_height(&self) -> TextContentLayoutResult {
        let width = self.get_width(self.width());
        let mut paragraph_builders = self.paragraph_builder_group_from_text(None);

        let normalized_line_height =
            calculate_normalized_line_height(&mut paragraph_builders, width);

        let paragraphs = build_paragraphs_from_paragraph_builders(
            &mut paragraph_builders,
            width,
            self.keeps_lines_unwrapped(),
        );
        let height = paragraphs
            .iter()
            .flatten()
            .fold(0.0, |auto_height, paragraph| {
                auto_height + paragraph.height()
            });
        let size = TextContentSize::new_with_normalized_line_height(
            width,
            height.ceil(),
            DEFAULT_TEXT_CONTENT_SIZE,
            normalized_line_height,
        );
        TextContentLayoutResult(paragraph_builders, paragraphs, size)
    }

    /// Performs a Fixed text layout.
    fn text_layout_fixed(&self) -> TextContentLayoutResult {
        let width = self.get_width(self.width());
        let mut paragraph_builders = self.paragraph_builder_group_from_text(None);

        let normalized_line_height =
            calculate_normalized_line_height(&mut paragraph_builders, width);

        let paragraphs = build_paragraphs_from_paragraph_builders(
            &mut paragraph_builders,
            width,
            self.keeps_lines_unwrapped(),
        );
        let paragraph_height = paragraphs
            .iter()
            .flatten()
            .fold(0.0, |auto_height, paragraph| {
                auto_height + paragraph.height()
            });

        let size = TextContentSize::new_with_normalized_line_height(
            width.ceil(),
            paragraph_height.ceil(),
            DEFAULT_TEXT_CONTENT_SIZE,
            normalized_line_height,
        );
        TextContentLayoutResult(paragraph_builders, paragraphs, size)
    }

    /// Whether a paragraph wider than the layout stays on one line: text on
    /// a curve runs along it and hides past an open end.
    pub fn keeps_lines_unwrapped(&self) -> bool {
        self.warp
            .as_ref()
            .and_then(TextWarp::layout_width)
            .is_some()
    }

    pub fn get_width(&self, width: f32) -> f32 {
        if let Some(layout_width) = self.warp.as_ref().and_then(TextWarp::layout_width) {
            return layout_width;
        }
        if self.grow_type() == GrowType::AutoWidth {
            self.auto_width_line_width(self.size.width, width)
        } else {
            width
        }
    }

    pub fn get_height(&self, width: f32) -> f32 {
        let mut paragraph_builders = self.paragraph_builder_group_from_text(None);
        let paragraphs = build_paragraphs_from_paragraph_builders(
            &mut paragraph_builders,
            width,
            self.keeps_lines_unwrapped(),
        );
        let paragraph_height = paragraphs
            .iter()
            .flatten()
            .fold(0.0, |auto_height, paragraph| {
                auto_height + paragraph.height()
            });
        paragraph_height
    }

    pub fn needs_update_layout(&self) -> bool {
        self.layout.needs_update()
    }

    /// True when cached Skia paragraphs can be painted as-is (no rebuild/layout).
    pub fn has_usable_paint_layout(&self, shape: &Shape) -> bool {
        if self.layout.needs_update() || self.layout_version != self.content_version {
            return false;
        }
        self.layout_matches_paint_container(shape) && self.paint_size_matches(&shape.selrect())
    }

    /// True when some span has a fill laid over the whole box (gradient or image).
    fn has_box_relative_fills(&self) -> bool {
        self.paragraphs.iter().any(|paragraph| {
            paragraph.children().iter().any(|span| {
                span.fills
                    .iter()
                    .any(|fill| !matches!(fill, shapes::Fill::Solid(_)))
            })
        })
    }

    /// True when the cached fill shaders fit a box of `selrect`'s size.
    fn paint_size_matches(&self, selrect: &Rect) -> bool {
        if !self.has_box_relative_fills() {
            return true;
        }
        self.layout_paint_size.is_some_and(|(width, height)| {
            (width - selrect.width()).abs() < 0.01 && (height - selrect.height()).abs() < 0.01
        })
    }

    pub(crate) fn layout_cache_versions_match(&self) -> bool {
        !self.layout.needs_update() && self.layout_version == self.content_version
    }

    pub(crate) fn layout_matches_paint_container(&self, shape: &Shape) -> bool {
        if self.grow_type() == GrowType::AutoWidth {
            return self.auto_width_layout_matches(shape.selrect().width());
        }
        let Some(layout_w) = self.layout_width else {
            return false;
        };
        let container_w = self.get_width(shape.selrect().width());
        (layout_w - container_w).abs() < f32::EPSILON
    }

    /// True when any span requests underline/overline/line-through (custom draw path).
    pub fn has_text_decorations(&self) -> bool {
        self.paragraphs().iter().any(|paragraph| {
            paragraph.children().iter().any(|span| {
                matches!(
                    span.text_decoration,
                    Some(d) if d != skia::textlayout::TextDecoration::NO_DECORATION
                )
            })
        })
    }

    pub fn set_layout_from_result(
        &mut self,
        result: TextContentLayoutResult,
        default_width: f32,
        default_height: f32,
    ) {
        let mut paragraphs = result.1;
        let (warp_frame, clusters) = match &self.warp {
            Some(warp) => (
                WarpFrame::new(stacked_paragraphs(&mut paragraphs), warp.bends_glyphs()),
                glyph_clusters(stacked_paragraphs(&mut paragraphs)),
            ),
            None => (None, Vec::new()),
        };
        self.layout.set(result.0, paragraphs);
        self.layout.warp_frame = warp_frame;
        self.layout.glyph_clusters = Rc::new(clusters);
        self.size
            .copy_finite_size(result.2, default_width, default_height);
        // Paragraph paints (incl. absolute image/gradient shaders) were built
        // against `self.bounds()` in `paragraph_builder_group_from_text`.
        self.layout_paint_origin = Some(Point::new(self.bounds.x(), self.bounds.y()));
        self.layout_paint_size = Some((self.bounds.width(), self.bounds.height()));
    }

    pub fn force_next_layout_update(&mut self) {
        self.layout_width = None;
        self.layout_paint_origin = None;
        self.layout_paint_size = None;
        self.layout.cached_extrect.set(None);
        // Bump the content version so update_layout can't early-return: auto-width
        // shapes always match their container and clearing the cache above doesn't
        // flip needs_update(), so a late font resolution would otherwise be skipped.
        self.content_version = self.content_version.wrapping_add(1);
    }

    pub fn update_layout(&mut self, selrect: Rect) -> TextContentSize {
        // Keep bounds in sync before building paints so absolute fill shaders
        // match the container we are laying out for.
        self.set_xywh(selrect.x(), selrect.y(), selrect.width(), selrect.height());

        // Auto-width ignores selrect width, unless a layout fills it, so
        // get-text-dimensions can reuse the cached layout.
        let layout_matches_container = if self.grow_type() == GrowType::AutoWidth {
            self.auto_width_layout_matches(selrect.width())
        } else {
            self.layout_width
                .is_some_and(|w| (w - selrect.width()).abs() < f32::EPSILON)
        };

        if !self.layout.needs_update()
            && self.layout_version == self.content_version
            && layout_matches_container
            && self.paint_size_matches(&selrect)
        {
            return self.size;
        }

        self.size.set_size(selrect.width(), selrect.height());

        match self.grow_type() {
            GrowType::AutoHeight => {
                let result = self.text_layout_auto_height();
                self.layout_width = Some(result.2.width);
                self.set_layout_from_result(result, selrect.width(), selrect.height());
            }
            GrowType::AutoWidth => {
                let result = self.text_layout_auto_width();
                self.layout_width = Some(if self.fill_width {
                    let content_width = result.2.width - PARAGRAPH_SET_MARGIN_RIGHT;
                    self.auto_width_line_width(content_width, selrect.width())
                } else {
                    result.2.width
                });
                self.set_layout_from_result(result, selrect.width(), selrect.height());
            }
            GrowType::Fixed => {
                let result = self.text_layout_fixed();
                self.layout_width = Some(selrect.width());
                self.set_layout_from_result(result, selrect.width(), selrect.height());
            }
        }

        if self.is_empty() {
            let (placeholder_width, placeholder_height) = self.placeholder_dimensions(selrect);
            self.size.width = placeholder_width;
            self.size.height = placeholder_height;
            self.size.max_width = placeholder_width;
        }

        self.layout_version = self.content_version;
        self.size
    }

    /// Return true when the content represents a freshly created empty text.
    /// We consider it empty only if there is exactly one paragraph with a single
    /// span whose text buffer is empty. Any additional paragraphs or characters
    /// mean the user has already entered content.
    fn is_empty(&self) -> bool {
        if self.paragraphs.len() != 1 {
            return false;
        }

        let paragraph = match self.paragraphs.first() {
            Some(paragraph) => paragraph,
            None => return true,
        };
        if paragraph.children().len() != 1 {
            return false;
        }

        let span = match paragraph.children().first() {
            Some(span) => span,
            None => return true,
        };

        span.text.is_empty()
    }

    /// Compute the placeholder size used while the text is still empty. We ask
    /// Skia to measure a single glyph using the span's typography so the editor
    /// shows a caret-sized box that reflects the selected font, size and spacing.
    /// If that fails we fall back to the previous WASM size or the incoming
    /// selrect dimensions.
    fn placeholder_dimensions(&self, selrect: Rect) -> (f32, f32) {
        if let Some(paragraph) = self.paragraphs.first() {
            if let Some(span) = paragraph.children().first() {
                let fonts = get_font_collection();
                let fallback_fonts = get_fallback_fonts();
                let paragraph_style = paragraph.paragraph_to_style();
                let mut builder = ParagraphBuilder::new(&paragraph_style, fonts);

                let text_style = span.to_style(
                    &self.bounds(),
                    fallback_fonts,
                    false,
                    paragraph.line_height(),
                );

                builder.push_style(&text_style);
                builder.add_text("0");

                let mut paragraph_layout = builder.build();
                paragraph_layout.layout(f32::MAX);

                let width = paragraph_layout.max_intrinsic_width();
                let height = paragraph_layout.height();

                return (width, height);
            }
        }

        let fallback_width = selrect.width().max(self.size.width);
        let fallback_height = selrect.height().max(self.size.height);

        (fallback_width, fallback_height)
    }

    #[allow(dead_code)]
    pub fn intersect_position_in_shape(&self, shape: &Shape, x_pos: f32, y_pos: f32) -> bool {
        let rect = shape.selrect;
        let mut matrix = Matrix::new_identity();
        let center = shape.center();
        let Some(inv_transform) = &shape.transform.invert() else {
            return false;
        };
        matrix.pre_translate(center);
        matrix.pre_concat(inv_transform);
        matrix.pre_translate(-center);

        let result = matrix.map_point((x_pos, y_pos));

        let x_pos = result.x;
        let y_pos = result.y;

        x_pos >= rect.x() && x_pos <= rect.right() && y_pos >= rect.y() && y_pos <= rect.bottom()
    }

    pub fn intersect_position_in_text(&self, shape: &Shape, x_pos: f32, y_pos: f32) -> bool {
        let rect = self.content_rect(&shape.selrect, shape.vertical_align);
        let mut matrix = Matrix::new_identity();
        let center = shape.center();
        let Some(inv_transform) = &shape.transform.invert() else {
            return false;
        };
        matrix.pre_translate(center);
        matrix.pre_concat(inv_transform);
        matrix.pre_translate(-center);

        let result = matrix.map_point((x_pos, y_pos));

        // Change coords to content space
        let x_pos = result.x - rect.x();
        let y_pos = result.y - rect.y();

        if !self.layout.paragraphs.is_empty() {
            // Reuse stored laid-out paragraphs
            paragraph_intersects(
                self.layout
                    .paragraphs
                    .iter()
                    .flat_map(|group| group.first()),
                x_pos,
                y_pos,
            )
        } else {
            let width = self.width();
            let mut paragraph_builders = self.paragraph_builder_group_from_text(None);
            let paragraphs = build_paragraphs_from_paragraph_builders(
                &mut paragraph_builders,
                width,
                self.keeps_lines_unwrapped(),
            );

            paragraph_intersects(paragraphs.iter().flatten(), x_pos, y_pos)
        }
    }
}

impl Default for TextContent {
    fn default() -> Self {
        Self {
            paragraphs: vec![],
            bounds: Rect::default(),
            grow_type: GrowType::Fixed,
            size: TextContentSize::default(),
            layout: TextContentLayout::new(),
            content_version: 0,
            layout_version: 0,
            layout_width: None,
            fill_width: false,
            layout_paint_origin: None,
            layout_paint_size: None,
            trailing_space_anchors: RefCell::new(None),
            warp: None,
            warp_version: 0,
            bent_glyphs: RefCell::new(BentGlyphs::default()),
        }
    }
}

pub type TextAlign = skia::textlayout::TextAlign;
pub type TextDirection = skia::textlayout::TextDirection;
pub type TextDecoration = skia::textlayout::TextDecoration;

#[derive(Debug, PartialEq, Clone, Copy)]
pub enum TextTransform {
    Lowercase,
    Uppercase,
    Capitalize,
}

#[derive(Debug, PartialEq, Clone, Copy, Default)]
pub enum ListStyleType {
    #[default]
    None,
    Disc,
}

// FIXME: Rethink this type. We'll probably need to move the serialization to the
// wasm module and store here meaningful model values (and/or skia type aliases)
#[derive(Debug, PartialEq, Clone)]
pub struct Paragraph {
    text_align: TextAlign,
    text_direction: TextDirection,
    text_decoration: Option<TextDecoration>,
    text_transform: Option<TextTransform>,
    line_height: f32,
    letter_spacing: f32,
    list_style_type: ListStyleType,
    children: Vec<TextSpan>,
}

impl Default for Paragraph {
    fn default() -> Self {
        Self {
            text_align: TextAlign::default(),
            text_direction: TextDirection::LTR,
            text_decoration: None,
            text_transform: None,
            line_height: 1.0,
            letter_spacing: 0.0,
            list_style_type: ListStyleType::None,
            children: vec![],
        }
    }
}

impl Paragraph {
    #[allow(clippy::too_many_arguments)]
    pub fn new(
        text_align: TextAlign,
        text_direction: TextDirection,
        text_decoration: Option<TextDecoration>,
        text_transform: Option<TextTransform>,
        line_height: f32,
        letter_spacing: f32,
        children: Vec<TextSpan>,
    ) -> Self {
        Self {
            text_align,
            text_direction,
            text_decoration,
            text_transform,
            line_height,
            letter_spacing,
            list_style_type: ListStyleType::None,
            children,
        }
    }

    pub fn with_list_style_type(mut self, list_style_type: ListStyleType) -> Self {
        self.list_style_type = list_style_type;
        self
    }

    pub fn children(&self) -> &[TextSpan] {
        &self.children
    }

    pub fn children_mut(&mut self) -> &mut Vec<TextSpan> {
        &mut self.children
    }

    fn set_span_positions(&mut self, index: u32) {
        for (span_index, span) in self.children.iter_mut().enumerate() {
            span.set_position(index, span_index as u32);
        }
    }

    fn char_count(&self) -> usize {
        self.children
            .iter()
            .map(|span| span.text.chars().count())
            .sum()
    }

    /// Translate a character offset into the UTF-16 offset Skia indexes by.
    /// Both differ on astral-plane characters (emoji) and whenever a text
    /// transform changes the length of the laid out text (`ß` -> `SS`).
    pub fn char_offset_to_utf16(&self, char_offset: usize) -> usize {
        let mut remaining = char_offset;
        let mut utf16 = 0;
        for span in &self.children {
            if remaining == 0 {
                break;
            }
            let span_len = span.text.chars().count();
            let take = remaining.min(span_len);
            let prefix: String = span.text.chars().take(take).collect();
            utf16 += span.transform_text(&prefix).encode_utf16().count();
            remaining -= take;
        }
        utf16
    }

    /// Translate a UTF-16 offset coming from Skia into a character offset.
    /// An offset inside a character rounds up, so it never splits a glyph.
    pub fn utf16_offset_to_char(&self, utf16_offset: usize) -> usize {
        let (mut low, mut high) = (0, self.char_count());
        while low < high {
            let middle = (low + high) / 2;
            if self.char_offset_to_utf16(middle) < utf16_offset {
                low = middle + 1;
            } else {
                high = middle;
            }
        }
        low
    }

    fn text(&self) -> String {
        self.children
            .iter()
            .map(|span| span.text.as_str())
            .collect()
    }

    /// Char offset of the grapheme boundary before `char_offset`, so emojis
    /// made of several chars are one step.
    pub fn prev_grapheme_offset(&self, char_offset: usize) -> usize {
        let mut boundary = 0;
        for grapheme in self.text().graphemes(true) {
            let next = boundary + grapheme.chars().count();
            if next >= char_offset {
                break;
            }
            boundary = next;
        }
        boundary
    }

    /// Char offset of the grapheme boundary after `char_offset`.
    pub fn next_grapheme_offset(&self, char_offset: usize) -> usize {
        let mut boundary = 0;
        for grapheme in self.text().graphemes(true) {
            boundary += grapheme.chars().count();
            if boundary > char_offset {
                break;
            }
        }
        boundary
    }

    pub fn line_height(&self) -> f32 {
        self.line_height
    }

    pub fn letter_spacing(&self) -> f32 {
        self.letter_spacing
    }

    pub fn text_align(&self) -> TextAlign {
        self.text_align
    }

    pub fn text_direction(&self) -> TextDirection {
        self.text_direction
    }

    pub fn text_decoration(&self) -> Option<TextDecoration> {
        self.text_decoration
    }

    pub fn text_transform(&self) -> Option<TextTransform> {
        self.text_transform
    }

    pub fn list_style_type(&self) -> ListStyleType {
        self.list_style_type
    }

    pub fn paragraph_to_style(&self) -> ParagraphStyle {
        let mut style = ParagraphStyle::default();

        style.set_height(self.line_height);
        style.set_text_align(self.text_align);
        style.set_text_direction(self.text_direction);
        style.set_replace_tab_characters(false);
        style.set_apply_rounding_hack(true);
        style.set_text_height_behavior(skia::textlayout::TextHeightBehavior::All);
        style
    }

    pub fn scale_content(&mut self, value: f32) {
        self.letter_spacing *= value;
        self.children
            .iter_mut()
            .for_each(|l| l.scale_content(value));
    }
}

/// Capitalize the first letter of each word, preserving all original whitespace.
/// Matches CSS `text-transform: capitalize` behavior: a "word" starts after
/// any non-letter character (whitespace, punctuation, digits, symbols).
fn capitalize_words(text: &str) -> String {
    let mut result = String::with_capacity(text.len());
    let mut capitalize_next = true;
    for c in text.chars() {
        if c.is_alphabetic() {
            if capitalize_next {
                result.extend(c.to_uppercase());
            } else {
                result.push(c);
            }
            capitalize_next = false;
        } else {
            result.push(c);
            capitalize_next = true;
        }
    }
    result
}

/// Mark height as a fraction of the tight glyph box.
const OVERVIEW_INK_RATIO: f32 = 0.62;

/// Mark width as a fraction of the tight glyph box. The rest is the white
/// between letters.
const OVERVIEW_MARK_RATIO: f32 = 0.42;

/// Add `text`, pushing every '\t' as a one em wide placeholder.
/// Ends a paragraph with a zero-size placeholder, so Skia doesn't trim the spaces before it
/// and measures and paints them.
pub fn add_trailing_space_anchor(builder: &mut ParagraphBuilder) {
    builder.add_placeholder(&PlaceholderStyle::new(
        0.0,
        0.0,
        PlaceholderAlignment::Baseline,
        TextBaseline::Alphabetic,
        0.0,
    ));
}

fn ends_with_trailing_space(paragraph: &Paragraph) -> bool {
    paragraph
        .children()
        .iter()
        .rev()
        .map(|span| span.apply_text_transform())
        .find(|text| !text.is_empty())
        .and_then(|text| text.chars().last())
        .is_some_and(|ch| {
            ch.is_whitespace() && !matches!(ch, '\n' | '\r' | '\u{2028}' | '\u{2029}')
        })
}

pub fn add_text_with_tabs(builder: &mut ParagraphBuilder, text: &str, font_size: f32) {
    let tab = PlaceholderStyle::new(
        font_size,
        0.0,
        PlaceholderAlignment::Baseline,
        TextBaseline::Alphabetic,
        0.0,
    );

    for (index, segment) in text.split('\t').enumerate() {
        if index > 0 {
            builder.add_placeholder(&tab);
        }
        builder.add_text(segment);
    }
}

/// Push `text` as presentation runs. `make_style` supplies paint/size; this
/// overrides `font_families` per run (text vs emoji).
pub fn push_text_with_presentation_styles<F>(
    builder: &mut ParagraphBuilder,
    text: &str,
    span: &TextSpan,
    fallback_fonts: &HashSet<String>,
    mut make_style: F,
) where
    F: FnMut() -> skia::textlayout::TextStyle,
{
    let primary = format!("{}", span.font_family);
    let default = default_font();
    for (kind, run) in split_presentation_runs(text) {
        let mut style = make_style();
        let families = font_families_for(
            kind,
            primary.clone(),
            default.clone(),
            DEFAULT_EMOJI_FONT,
            fallback_fonts,
        );
        style.set_font_families(&families);
        builder.push_style(&style);
        add_text_with_tabs(builder, &run, span.font_size);
    }
}

/// Filter control characters below U+0020, preserving tabs and line breaks.
/// Browser-dependent: Firefox drops them, others replace with space.
fn process_ignored_chars(text: &str, browser: u8) -> String {
    text.chars()
        .filter_map(|c| {
            if c == '\t' || c == '\n' || c == '\r' || c == '\u{2028}' || c == '\u{2029}' {
                return Some(c);
            }
            if c < '\u{0020}' {
                if browser == Browser::Firefox as u8 {
                    None
                } else {
                    Some(' ')
                }
            } else {
                Some(c)
            }
        })
        .collect()
}

#[derive(Debug, PartialEq, Clone)]
pub struct TextSpan {
    pub text: String,
    pub font_family: FontFamily,
    pub font_size: f32,
    pub line_height: f32,
    pub letter_spacing: f32,
    pub font_weight: i32,
    pub font_variant_id: Uuid,
    pub text_decoration: Option<TextDecoration>,
    pub text_transform: Option<TextTransform>,
    pub text_direction: TextDirection,
    pub fills: Vec<shapes::Fill>,
    pub paragraph_position: u32,
    pub span_position: u32,
}

impl TextSpan {
    /// Fill at `layer` counting from the bottom (`0` = last / bottommost fill).
    pub fn fills_from_bottom(&self, layer: usize) -> Option<&shapes::Fill> {
        if layer < self.fills.len() {
            Some(&self.fills[self.fills.len() - 1 - layer])
        } else {
            None
        }
    }

    /// Topmost solid fill, for overview marks. Gradients and images return
    /// `None` so the text stays on the glyph path.
    fn overview_color(&self) -> Option<skia::Color> {
        if self.fills.is_empty()
            || self
                .fills
                .iter()
                .any(|fill| !matches!(fill, shapes::Fill::Solid(_)))
        {
            return None;
        }
        match self.fills.last() {
            Some(shapes::Fill::Solid(shapes::SolidColor(color))) => Some(*color),
            _ => None,
        }
    }

    #[allow(clippy::too_many_arguments)]
    pub fn new(
        text: String,
        font_family: FontFamily,
        font_size: f32,
        line_height: f32,
        letter_spacing: f32,
        text_decoration: Option<TextDecoration>,
        text_transform: Option<TextTransform>,
        text_direction: TextDirection,
        font_weight: i32,
        font_variant_id: Uuid,
        fills: Vec<shapes::Fill>,
    ) -> Self {
        Self {
            text,
            font_family,
            font_size,
            line_height,
            letter_spacing,
            text_decoration,
            text_transform,
            text_direction,
            font_weight,
            font_variant_id,
            fills,
            paragraph_position: u32::MAX,
            span_position: u32::MAX,
        }
    }

    pub fn set_text(&mut self, text: String) {
        self.text = text;
    }

    pub fn set_position(&mut self, paragraph: u32, span: u32) {
        self.paragraph_position = paragraph;
        self.span_position = span;
    }

    pub fn to_style(
        &self,
        content_bounds: &Rect,
        fallback_fonts: &HashSet<String>,
        remove_alpha: bool,
        paragraph_line_height: f32,
    ) -> skia::textlayout::TextStyle {
        self.to_style_with_paint(
            content_bounds,
            fallback_fonts,
            remove_alpha,
            paragraph_line_height,
            None,
        )
    }

    fn to_style_with_paint(
        &self,
        content_bounds: &Rect,
        fallback_fonts: &HashSet<String>,
        remove_alpha: bool,
        paragraph_line_height: f32,
        fill_layer_from_bottom: Option<usize>,
    ) -> skia::textlayout::TextStyle {
        let mut style = skia::textlayout::TextStyle::default();
        let paint = if remove_alpha {
            let mut paint = paint::Paint::default();
            paint.set_color(skia::Color::BLACK);
            paint.set_alpha(255);
            paint
        } else if let Some(layer) = fill_layer_from_bottom {
            if layer < self.fills.len() {
                let fill_idx = self.fills.len() - 1 - layer;
                self.fills[fill_idx].to_paint(content_bounds, true)
            } else {
                let mut paint = paint::Paint::default();
                paint.set_color(skia::Color::TRANSPARENT);
                paint
            }
        } else {
            merge_fills(&self.fills, *content_bounds)
        };

        let max_line_height = f32::max(paragraph_line_height, self.line_height);
        style.set_height(max_line_height);
        style.set_height_override(true);
        style.set_foreground_paint(&paint);
        style.set_decoration_type(match self.text_decoration {
            Some(text_decoration) => text_decoration,
            None => skia::textlayout::TextDecoration::NO_DECORATION,
        });

        // Trick to avoid showing the text decoration
        style.set_decoration_thickness_multiplier(0.0);

        // Text presentation stack; emoji runs override this in
        // push_text_with_presentation_styles.
        let font_families = font_families_for(
            Presentation::Text,
            self.serialized_font_family(),
            default_font(),
            DEFAULT_EMOJI_FONT,
            fallback_fonts,
        );
        style.set_font_families(&font_families);
        style.set_font_size(self.font_size);
        style.set_letter_spacing(self.letter_spacing);
        style.set_half_leading(true);

        style
    }

    pub fn to_stroke_style(
        &self,
        stroke_paint: &Paint,
        fallback_fonts: &HashSet<String>,
        remove_alpha: bool,
        paragraph_line_height: f32,
    ) -> skia::textlayout::TextStyle {
        let mut style = self.to_style(
            &Rect::default(),
            fallback_fonts,
            remove_alpha,
            paragraph_line_height,
        );
        if remove_alpha {
            let mut paint = skia::Paint::default();
            paint.set_style(stroke_paint.style());
            paint.set_stroke_width(stroke_paint.stroke_width());
            paint.set_color(skia::Color::BLACK);
            paint.set_alpha(255);
            style.set_foreground_paint(&paint);
        } else {
            style.set_foreground_paint(stroke_paint);
        }

        style.set_font_size(self.font_size);
        style.set_letter_spacing(self.letter_spacing);
        style.set_decoration_type(match self.text_decoration {
            Some(text_decoration) => text_decoration,
            None => skia::textlayout::TextDecoration::NO_DECORATION,
        });
        style
    }

    fn serialized_font_family(&self) -> String {
        format!("{}", self.font_family)
    }

    pub fn transform_text(&self, text: &str) -> String {
        let text = process_ignored_chars(text, crate::globals::current_browser());
        match self.text_transform {
            Some(TextTransform::Uppercase) => text.to_uppercase(),
            Some(TextTransform::Lowercase) => text.to_lowercase(),
            Some(TextTransform::Capitalize) => capitalize_words(&text),
            None => text,
        }
    }

    pub fn apply_text_transform(&self) -> String {
        self.transform_text(&self.text)
    }

    pub fn scale_content(&mut self, value: f32) {
        self.font_size *= value;
    }

    pub fn is_transparent(&self) -> bool {
        self.fills.iter().all(|fill| match fill {
            shapes::Fill::Solid(shapes::SolidColor(color)) => color.a() == 0,
            _ => false,
        })
    }
}

#[derive(Debug, Copy, Clone)]
pub struct PositionData {
    pub paragraph: u32,
    pub span: u32,
    pub start_pos: u32,
    pub end_pos: u32,
    pub x: f32,
    pub y: f32,
    pub width: f32,
    pub height: f32,
    pub direction: u32,
}

#[derive(Debug)]
pub struct ParagraphLayout {
    pub paragraph: skia::textlayout::Paragraph,
    pub x: f32,
    pub y: f32,
    pub decorations: Vec<TextDecorationSegment>,
    pub marker: Option<ListMarker>,
}

#[derive(Debug)]
pub struct TextLayoutData {
    pub position_data: Vec<PositionData>,
    pub paragraphs: Vec<ParagraphLayout>,
    /// Flat frame of a warped text.
    pub warp_frame: Option<WarpFrame>,
}

fn direction_to_int(direction: TextDirection) -> u32 {
    match direction {
        TextDirection::RTL => 0,
        TextDirection::LTR => 1,
    }
}

/// The first paragraph of each group, stacked from the origin.
fn stacked_paragraphs(
    groups: &mut [Vec<skia::textlayout::Paragraph>],
) -> impl Iterator<Item = (&mut skia::textlayout::Paragraph, Point)> {
    let mut top = 0.0;
    groups
        .iter_mut()
        .filter_map(|group| group.first_mut())
        .map(move |paragraph| {
            let origin = Point::new(0.0, top);
            top += paragraph.height();
            (paragraph, origin)
        })
}

pub fn calculate_text_layout_data(
    shape: &Shape,
    text_content: &TextContent,
    paragraph_builder_groups: &mut [ParagraphBuilderGroup],
    skip_position_data: bool,
) -> TextLayoutData {
    let selrect_width = shape.selrect().width();
    let text_width = text_content.get_width(selrect_width);
    let selrect_height = shape.selrect().height();
    let x = shape.selrect.x();
    let base_y = shape.selrect.y();
    let mut position_data: Vec<PositionData> = Vec::new();
    let mut previous_line_height = text_content.normalized_line_height();
    let text_paragraphs = text_content.paragraphs();

    // 1. Build + layout each paragraph once, recording heights as we go.
    let mut paragraph_heights: Vec<f32> = Vec::new();
    let mut built_groups: Vec<Vec<skia::textlayout::Paragraph>> =
        Vec::with_capacity(paragraph_builder_groups.len());
    for paragraph_builder_group in paragraph_builder_groups.iter_mut() {
        let group_len = paragraph_builder_group.len();
        let mut paragraph_offset_y = previous_line_height;
        let mut group_paragraphs: Vec<skia::textlayout::Paragraph> = Vec::with_capacity(group_len);
        for (builder_index, paragraph_builder) in paragraph_builder_group.iter_mut().enumerate() {
            let mut skia_paragraph = paragraph_builder.build();
            layout_paragraph(
                &mut skia_paragraph,
                text_width,
                text_content.keeps_lines_unwrapped(),
            );
            if builder_index == group_len - 1 {
                if skia_paragraph.get_line_metrics().is_empty() {
                    paragraph_offset_y = skia_paragraph.ideographic_baseline();
                } else {
                    paragraph_offset_y = skia_paragraph.height();
                }
            }
            if builder_index == 0 {
                paragraph_heights.push(skia_paragraph.height());
            }
            group_paragraphs.push(skia_paragraph);
        }
        previous_line_height = paragraph_offset_y;
        built_groups.push(group_paragraphs);
    }

    // 2. Position each built paragraph using the heights from step 1.
    let total_text_height: f32 = paragraph_heights.iter().sum();
    let vertical_offset =
        vertical_align_offset(selrect_height, total_text_height, shape.vertical_align());
    let mut paragraph_layouts: Vec<ParagraphLayout> = Vec::new();
    let mut y_accum = base_y + vertical_offset;
    // Last list marker of each builder, so an empty item borrows its pass' paint.
    let mut previous_markers: Vec<Option<ListMarker>> = Vec::new();
    let mut first_in_group: Vec<bool> = Vec::new();
    for (i, group_paragraphs) in built_groups.into_iter().enumerate() {
        // For each paragraph in the group (e.g., fill, stroke, etc.)
        for (builder_index, skia_paragraph) in group_paragraphs.into_iter().enumerate() {
            if previous_markers.len() <= builder_index {
                previous_markers.resize(builder_index + 1, None);
            }
            let decorations = text_paragraphs
                .get(i)
                .map(|text_paragraph| {
                    decoration_segments(&skia_paragraph, text_paragraph, x, y_accum)
                })
                .unwrap_or_default();
            let marker = text_paragraphs.get(i).and_then(|text_paragraph| {
                list_marker(
                    &skia_paragraph,
                    text_paragraph,
                    x,
                    y_accum,
                    text_width,
                    previous_markers[builder_index].as_ref(),
                )
            });
            if marker.is_some() {
                previous_markers[builder_index] = marker.clone();
            }
            first_in_group.push(builder_index == 0);
            paragraph_layouts.push(ParagraphLayout {
                paragraph: skia_paragraph,
                x,
                y: y_accum,
                decorations,
                marker,
            });
        }
        y_accum += paragraph_heights[i];
    }

    let warp_frame = text_content.warp().and_then(|warp| {
        let firsts = paragraph_layouts
            .iter_mut()
            .zip(&first_in_group)
            .filter(|(_, first)| **first)
            .map(|(layout, _)| (&mut layout.paragraph, Point::new(layout.x, layout.y)));
        WarpFrame::new(firsts, warp.bends_glyphs())
    });

    // Calculate position data from paragraph_layouts
    if !skip_position_data {
        let warped = warp_frame.and_then(|frame| {
            text_content
                .warp()
                .map(|warp| (warp.framed(frame.flat_box), frame.anchor))
        });
        for (paragraph_index, para_layout) in paragraph_layouts.iter().enumerate() {
            let current_y = para_layout.y;
            let text_paragraph = text_paragraphs.get(paragraph_index);
            if let Some(text_para) = text_paragraph {
                let mut span_ranges: Vec<(usize, usize, usize, String)> = vec![];
                let mut cur = 0;
                for (span_index, span) in text_para.children().iter().enumerate() {
                    let text: String = span.apply_text_transform();
                    let text_len = text.encode_utf16().count();
                    span_ranges.push((cur, cur + text_len, span_index, text));
                    cur += text_len;
                }
                for (start, end, span_index, text) in span_ranges {
                    // Warped text gets one entry per grapheme, so each box
                    // stays on its bent glyph.
                    if let Some((warp, anchor)) = &warped {
                        let mut offset = start;
                        for grapheme in text.graphemes(true) {
                            let next = offset + grapheme.encode_utf16().count();
                            for textbox in para_layout.paragraph.get_rects_for_range(
                                offset..next,
                                RectHeightStyle::Tight,
                                RectWidthStyle::Tight,
                            ) {
                                let rect = warp
                                    .bend_rect(textbox.rect.with_offset((x, current_y)), *anchor);
                                position_data.push(PositionData {
                                    paragraph: paragraph_index as u32,
                                    span: span_index as u32,
                                    start_pos: (offset - start) as u32,
                                    end_pos: (next - start) as u32,
                                    x: rect.x(),
                                    y: rect.y(),
                                    width: rect.width(),
                                    height: rect.height(),
                                    direction: direction_to_int(textbox.direct),
                                });
                            }
                            offset = next;
                        }
                        continue;
                    }

                    let rects = para_layout.paragraph.get_rects_for_range(
                        start..end,
                        RectHeightStyle::Tight,
                        RectWidthStyle::Tight,
                    );

                    for textbox in rects {
                        let direction = textbox.direct;
                        let mut rect = textbox.rect;
                        let cy = rect.top + rect.height() / 2.0;

                        // Get byte positions from Skia's transformed text layout
                        let start_pos = para_layout
                            .paragraph
                            .get_glyph_position_at_coordinate((rect.left + 0.1, cy))
                            .position as usize
                            - start;

                        let end_pos = para_layout
                            .paragraph
                            .get_glyph_position_at_coordinate((rect.right - 0.1, cy))
                            .position as usize
                            - start;

                        rect.offset((x, current_y));
                        position_data.push(PositionData {
                            paragraph: paragraph_index as u32,
                            span: span_index as u32,
                            start_pos: start_pos as u32,
                            end_pos: end_pos as u32,
                            x: rect.x(),
                            y: rect.y(),
                            width: rect.width(),
                            height: rect.height(),
                            direction: direction_to_int(direction),
                        });
                    }
                }
            }
        }
    }

    TextLayoutData {
        position_data,
        paragraphs: paragraph_layouts,
        warp_frame,
    }
}

pub fn calculate_position_data(
    shape: &Shape,
    text_content: &TextContent,
    skip_position_data: bool,
) -> Vec<PositionData> {
    let mut text_content = text_content.clone();
    text_content.update_layout(shape.selrect);

    let mut paragraph_builders = text_content.paragraph_builder_group_from_text(None);
    let layout_info = calculate_text_layout_data(
        shape,
        &text_content,
        &mut paragraph_builders,
        skip_position_data,
    );

    layout_info.position_data
}

#[cfg(test)]
pub(crate) mod tests {
    use super::*;
    use crate::globals::TestRenderResourcesGuard;
    use crate::render::RenderResources;

    #[test]
    fn vertical_align_top_keeps_the_content_at_the_origin() {
        assert_eq!(vertical_align_offset(200.0, 60.0, VerticalAlign::Top), 0.0);
    }

    #[test]
    fn vertical_align_center_takes_half_the_slack() {
        assert_eq!(
            vertical_align_offset(200.0, 60.0, VerticalAlign::Center),
            70.0
        );
    }

    #[test]
    fn vertical_align_bottom_takes_all_the_slack() {
        assert_eq!(
            vertical_align_offset(200.0, 60.0, VerticalAlign::Bottom),
            140.0
        );
    }

    #[test]
    fn vertical_align_offset_is_negative_when_content_overflows() {
        assert_eq!(
            vertical_align_offset(60.0, 200.0, VerticalAlign::Center),
            -70.0
        );
        assert_eq!(
            vertical_align_offset(60.0, 200.0, VerticalAlign::Bottom),
            -140.0
        );
    }

    #[test]
    fn capitalize_basic_words() {
        assert_eq!(capitalize_words("hello world"), "Hello World");
    }

    #[test]
    fn capitalize_preserves_leading_whitespace() {
        assert_eq!(capitalize_words(" hello"), " Hello");
    }

    #[test]
    fn capitalize_preserves_trailing_whitespace() {
        assert_eq!(capitalize_words("hello "), "Hello ");
    }

    #[test]
    fn capitalize_preserves_multiple_spaces() {
        assert_eq!(capitalize_words("hello  world"), "Hello  World");
    }

    #[test]
    fn capitalize_whitespace_only() {
        assert_eq!(capitalize_words(" "), " ");
        assert_eq!(capitalize_words("  "), "  ");
    }

    #[test]
    fn capitalize_empty_string() {
        assert_eq!(capitalize_words(""), "");
    }

    #[test]
    fn capitalize_single_char() {
        assert_eq!(capitalize_words("a"), "A");
    }

    #[test]
    fn capitalize_already_uppercase() {
        assert_eq!(capitalize_words("HELLO WORLD"), "HELLO WORLD");
    }

    #[test]
    fn capitalize_preserves_tabs_and_newlines() {
        assert_eq!(capitalize_words("hello\tworld"), "Hello\tWorld");
        assert_eq!(capitalize_words("hello\nworld"), "Hello\nWorld");
    }

    #[test]
    fn capitalize_after_punctuation() {
        assert_eq!(capitalize_words("(readonly)"), "(Readonly)");
        assert_eq!(capitalize_words("hello-world"), "Hello-World");
        assert_eq!(capitalize_words("one/two/three"), "One/Two/Three");
    }

    #[test]
    fn capitalize_after_digits() {
        assert_eq!(capitalize_words("item1name"), "Item1Name");
    }

    #[test]
    fn process_ignored_chars_preserves_spaces() {
        assert_eq!(process_ignored_chars("hello world", 0), "hello world");
    }

    #[test]
    fn process_ignored_chars_preserves_line_breaks() {
        assert_eq!(process_ignored_chars("hello\nworld", 0), "hello\nworld");
        assert_eq!(process_ignored_chars("hello\rworld", 0), "hello\rworld");
    }

    #[test]
    fn process_ignored_chars_preserves_tabs() {
        assert_eq!(process_ignored_chars("hello\tworld", 0), "hello\tworld");
        assert_eq!(
            process_ignored_chars("hello\tworld", Browser::Firefox as u8),
            "hello\tworld"
        );
    }

    #[test]
    fn process_ignored_chars_replaces_control_chars_chrome() {
        // U+0001 (SOH) should become space in non-Firefox
        assert_eq!(
            process_ignored_chars("a\x01b", Browser::Chrome as u8),
            "a b"
        );
    }

    #[test]
    fn process_ignored_chars_removes_control_chars_firefox() {
        assert_eq!(
            process_ignored_chars("a\x01b", Browser::Firefox as u8),
            "ab"
        );
    }

    pub(crate) fn test_paragraph(texts: &[&str]) -> Paragraph {
        let spans = texts
            .iter()
            .map(|text| {
                TextSpan::new(
                    text.to_string(),
                    FontFamily::new(Uuid::nil(), 400, crate::shapes::FontStyle::Normal),
                    14.0,
                    1.2,
                    0.0,
                    None,
                    None,
                    TextDirection::LTR,
                    400,
                    Uuid::nil(),
                    vec![],
                )
            })
            .collect();

        Paragraph::new(
            TextAlign::Left,
            TextDirection::LTR,
            None,
            None,
            1.2,
            0.0,
            spans,
        )
    }

    #[test]
    fn char_offsets_match_utf16_offsets_for_bmp_text() {
        let para = test_paragraph(&["Añadir"]);
        for offset in 0..=6 {
            assert_eq!(para.char_offset_to_utf16(offset), offset);
            assert_eq!(para.utf16_offset_to_char(offset), offset);
        }
    }

    #[test]
    fn char_offsets_account_for_astral_characters() {
        let para = test_paragraph(&["a", "😀b"]);

        assert_eq!(para.char_offset_to_utf16(0), 0);
        assert_eq!(para.char_offset_to_utf16(1), 1);
        assert_eq!(para.char_offset_to_utf16(2), 3);
        assert_eq!(para.char_offset_to_utf16(3), 4);

        assert_eq!(para.utf16_offset_to_char(0), 0);
        assert_eq!(para.utf16_offset_to_char(1), 1);
        assert_eq!(para.utf16_offset_to_char(3), 2);
        assert_eq!(para.utf16_offset_to_char(4), 3);
    }

    #[test]
    fn utf16_offset_inside_a_surrogate_pair_rounds_to_a_char_boundary() {
        let para = test_paragraph(&["a😀b"]);
        assert_eq!(para.utf16_offset_to_char(2), 2);
    }

    #[test]
    fn char_offsets_account_for_text_transforms() {
        // Skia lays out the transformed text, where "Straße" is "STRASSE".
        let mut para = test_paragraph(&["Straße"]);
        para.children_mut()[0].text_transform = Some(TextTransform::Uppercase);

        assert_eq!(para.char_offset_to_utf16(4), 4);
        assert_eq!(para.char_offset_to_utf16(6), 7);
        assert_eq!(para.char_offset_to_utf16(5), 6);
        assert_eq!(para.utf16_offset_to_char(7), 6);
    }

    #[test]
    fn grapheme_offsets_cross_whole_emojis() {
        let para = test_paragraph(&["A👍🏽👨\u{200d}👩\u{200d}👧e\u{301}"]);
        let boundaries = [0, 1, 3, 8, 10];
        for pair in boundaries.windows(2) {
            assert_eq!(para.next_grapheme_offset(pair[0]), pair[1]);
            assert_eq!(para.prev_grapheme_offset(pair[1]), pair[0]);
        }
        assert_eq!(para.next_grapheme_offset(2), 3);
        assert_eq!(para.prev_grapheme_offset(2), 1);
        assert_eq!(para.next_grapheme_offset(10), 10);
        assert_eq!(para.prev_grapheme_offset(0), 0);
    }

    #[test]
    fn grapheme_offsets_cross_an_emoji_split_across_spans() {
        let para = test_paragraph(&["A👍", "🏽B"]);
        assert_eq!(para.next_grapheme_offset(1), 3);
        assert_eq!(para.prev_grapheme_offset(3), 1);
    }

    fn sample_text_content() -> TextContent {
        let bounds = Rect::from_xywh(0.0, 0.0, 200.0, 100.0);
        let mut content = TextContent::new(bounds, GrowType::Fixed);
        content.add_paragraph(test_paragraph(&["hello"]));
        content
    }

    fn content_with_font_sizes(sizes: &[f32]) -> TextContent {
        let mut paragraph = test_paragraph(&["label"]);
        paragraph.children_mut()[0].font_size = sizes[0];
        if sizes.len() > 1 {
            let mut extra = test_paragraph(&["label"]);
            extra.children_mut()[0].font_size = sizes[1];
            let mut content =
                TextContent::new(Rect::from_xywh(0.0, 0.0, 80.0, 20.0), GrowType::Fixed);
            content.add_paragraph(paragraph);
            content.add_paragraph(extra);
            return content;
        }
        let mut content = TextContent::new(Rect::from_xywh(0.0, 0.0, 80.0, 20.0), GrowType::Fixed);
        content.add_paragraph(paragraph);
        content
    }

    #[test]
    fn glyphs_hide_when_the_body_is_under_four_device_pixels() {
        let content = content_with_font_sizes(&[14.0]);
        // 14 × 0.2 = 2.8px
        assert!(!content.glyphs_visible_at_scale(0.2));
        // 14 × 0.3 = 4.2px
        assert!(content.glyphs_visible_at_scale(0.3));
    }

    #[test]
    fn glyph_visibility_uses_the_largest_span() {
        let content = content_with_font_sizes(&[12.0, 48.0]);
        // 48 × 0.1 = 4.8px, even though the other span is 1.2px
        assert!(content.glyphs_visible_at_scale(0.1));
        assert_eq!(content.max_font_size(), 48.0);
    }

    #[test]
    fn empty_text_has_no_glyphs_to_show() {
        let content = TextContent::new(Rect::from_xywh(0.0, 0.0, 10.0, 10.0), GrowType::Fixed);
        assert!(!content.glyphs_visible_at_scale(1.0));
        assert!(content.overview_fills_are_solid());
    }

    fn overview_shape(text: &str, align: TextAlign, w: f32, h: f32) -> Shape {
        let span = TextSpan::new(
            text.to_string(),
            FontFamily::new(Uuid::nil(), 400, crate::shapes::FontStyle::Normal),
            16.0,
            1.5,
            0.0,
            None,
            None,
            TextDirection::LTR,
            400,
            Uuid::nil(),
            vec![shapes::Fill::Solid(shapes::SolidColor(skia::Color::BLACK))],
        );
        let paragraph = Paragraph::new(align, TextDirection::LTR, None, None, 1.5, 0.0, vec![span]);
        let mut content = TextContent::new(Rect::from_xywh(0.0, 0.0, w, h), GrowType::Fixed);
        content.add_paragraph(paragraph);
        let mut shape = Shape::new(Uuid::nil());
        shape.set_shape_type(shapes::Type::Text(content));
        shape.set_selrect(0.0, 0.0, w, h);
        shape
    }

    #[test]
    fn overview_runs_need_a_laid_out_cache() {
        let content = TextContent::new(Rect::from_xywh(0.0, 0.0, 100.0, 40.0), GrowType::Fixed);
        assert!(content
            .overview_runs(
                &Rect::from_xywh(0.0, 0.0, 100.0, 40.0),
                crate::shapes::VerticalAlign::Top
            )
            .is_none());
    }

    #[test]
    fn overview_ink_covers_the_line_not_the_frame() {
        let mut resources = RenderResources::try_new_headless().expect("headless resources");
        let _guard = TestRenderResourcesGuard::install(&mut resources);
        let shape = overview_shape("Enter a description...", TextAlign::Left, 292.0, 110.0);
        let content = shape.get_text_content();
        let selrect = shape.selrect();
        let runs = content
            .overview_runs(&selrect, crate::shapes::VerticalAlign::Top)
            .expect("laid out");

        // One mark per grapheme. "Enter a description..." is 5 + 1 + 14 marks,
        // with a wider hole at the word space than between letters.
        assert_eq!(runs.len(), 20);
        assert!(runs[0].0.height() < 16.0, "height {}", runs[0].0.height());
        assert!(runs[0].0.x() < 5.0, "x {}", runs[0].0.x());
        let letter_gap = runs[1].0.x() - runs[0].0.right();
        let word_gap = runs[5].0.x() - runs[4].0.right();
        assert!(letter_gap > 0.2, "letter gap {letter_gap}");
        assert!(word_gap > letter_gap + 1.0, "word gap {word_gap}");
        assert!(runs[19].0.right() < 220.0, "right {}", runs[19].0.right());
        assert!(runs[0].0.bottom() < 40.0, "bottom {}", runs[0].0.bottom());
    }

    #[test]
    fn overview_ink_treats_an_emoji_as_one_mark() {
        let mut resources = RenderResources::try_new_headless().expect("headless resources");
        let _guard = TestRenderResourcesGuard::install(&mut resources);
        let shape = overview_shape("hi 👍🏽", TextAlign::Left, 200.0, 40.0);
        let runs = shape
            .get_text_content()
            .overview_runs(&shape.selrect(), crate::shapes::VerticalAlign::Top)
            .expect("laid out");
        // "h", "i", and one skin-toned emoji — not one mark per code point.
        assert_eq!(runs.len(), 3);
    }

    #[test]
    fn overview_ink_centers_a_short_line() {
        let mut resources = RenderResources::try_new_headless().expect("headless resources");
        let _guard = TestRenderResourcesGuard::install(&mut resources);
        let shape = overview_shape("label", TextAlign::Center, 200.0, 80.0);
        let runs = shape
            .get_text_content()
            .overview_runs(&shape.selrect(), crate::shapes::VerticalAlign::Center)
            .expect("laid out");
        assert_eq!(runs.len(), 5);
        assert!(runs[1].0.x() > runs[0].0.right(), "letters touch");
        let ink = runs[0].0;
        assert!(ink.x() > 40.0, "x {}", ink.x());
        assert!(runs[4].0.right() < 160.0, "right {}", runs[4].0.right());
        assert!(ink.y() > 10.0, "y {}", ink.y());
        assert!(ink.bottom() < 70.0, "bottom {}", ink.bottom());
    }

    #[test]
    fn overview_marks_keep_each_span_color() {
        let mut resources = RenderResources::try_new_headless().expect("headless resources");
        let _guard = TestRenderResourcesGuard::install(&mut resources);
        let red = skia::Color::from_argb(255, 200, 0, 0);
        let blue = skia::Color::from_argb(255, 0, 0, 200);
        let red_span = TextSpan::new(
            "ab".to_string(),
            FontFamily::new(Uuid::nil(), 400, crate::shapes::FontStyle::Normal),
            16.0,
            1.2,
            0.0,
            None,
            None,
            TextDirection::LTR,
            400,
            Uuid::nil(),
            vec![shapes::Fill::Solid(shapes::SolidColor(red))],
        );
        let blue_span = TextSpan::new(
            "cd".to_string(),
            FontFamily::new(Uuid::nil(), 400, crate::shapes::FontStyle::Normal),
            16.0,
            1.2,
            0.0,
            None,
            None,
            TextDirection::LTR,
            400,
            Uuid::nil(),
            vec![shapes::Fill::Solid(shapes::SolidColor(blue))],
        );
        let paragraph = Paragraph::new(
            TextAlign::Left,
            TextDirection::LTR,
            None,
            None,
            1.2,
            0.0,
            vec![red_span, blue_span],
        );
        let mut content = TextContent::new(Rect::from_xywh(0.0, 0.0, 200.0, 40.0), GrowType::Fixed);
        content.add_paragraph(paragraph);
        let mut shape = Shape::new(Uuid::nil());
        shape.set_shape_type(shapes::Type::Text(content));
        shape.set_selrect(0.0, 0.0, 200.0, 40.0);

        let runs = shape
            .get_text_content()
            .overview_runs(&shape.selrect(), crate::shapes::VerticalAlign::Top)
            .expect("laid out");
        assert_eq!(runs.len(), 4);
        assert_eq!(runs[0].1, red);
        assert_eq!(runs[1].1, red);
        assert_eq!(runs[2].1, blue);
        assert_eq!(runs[3].1, blue);
        assert!(shape.get_text_content().overview_fills_are_solid());
    }

    #[test]
    fn has_usable_paint_layout_false_when_paragraphs_empty() {
        let content = TextContent::new(Rect::from_xywh(0.0, 0.0, 100.0, 50.0), GrowType::Fixed);
        let shape = Shape::new(Uuid::nil());
        assert!(!content.has_usable_paint_layout(&shape));
    }

    #[test]
    fn has_usable_paint_layout_false_when_versions_mismatch() {
        let mut content = sample_text_content();
        content.layout.paragraphs = Rc::new(vec![vec![]]);
        content.layout_width = Some(200.0);
        content.layout_version = 1;
        content.content_version = 2;
        let mut shape = Shape::new(Uuid::nil());
        shape.set_selrect(0.0, 0.0, 200.0, 100.0);
        assert!(!content.has_usable_paint_layout(&shape));
    }

    #[test]
    fn has_usable_paint_layout_true_when_cached_and_versions_match() {
        let mut content = sample_text_content();
        content.layout.paragraphs = Rc::new(vec![vec![]]);
        content.layout_width = Some(200.0);
        content.layout_version = 3;
        content.content_version = 3;
        let mut shape = Shape::new(Uuid::nil());
        shape.set_selrect(0.0, 0.0, 200.0, 100.0);
        assert!(content.has_usable_paint_layout(&shape));
    }

    #[test]
    fn has_usable_paint_layout_false_when_selrect_width_changed() {
        let mut content = sample_text_content();
        content.layout.paragraphs = Rc::new(vec![vec![]]);
        content.layout_width = Some(200.0);
        content.layout_version = 3;
        content.content_version = 3;
        let mut shape = Shape::new(Uuid::nil());
        shape.set_selrect(0.0, 0.0, 300.0, 100.0);
        assert!(!content.has_usable_paint_layout(&shape));
    }

    #[test]
    fn a_fixed_text_keeps_its_layout_when_its_width_has_a_fraction() {
        let mut resources = RenderResources::try_new_headless().expect("headless resources");
        let _guard = TestRenderResourcesGuard::install(&mut resources);
        let content = laid_out_content(GrowType::Fixed, "hello", 203.25);
        let mut shape = Shape::new(Uuid::nil());
        shape.set_selrect(0.0, 0.0, 203.25, 100.0);
        assert!(content.has_usable_paint_layout(&shape));
        // The size it reports still rounds the width up
        assert_eq!(content.size.width, 204.0);
    }

    fn text_shape_with_cached_layout(content: TextContent) -> Shape {
        let mut shape = Shape::new(Uuid::nil());
        shape.set_shape_type(shapes::Type::Text(content));
        shape.set_selrect(0.0, 0.0, 200.0, 100.0);
        shape
    }

    #[test]
    fn has_usable_paint_layout_false_when_rotated_and_resized() {
        let mut content = sample_text_content();
        content.layout.paragraphs = Rc::new(vec![vec![]]);
        content.layout_width = Some(200.0);
        content.layout_version = 3;
        content.content_version = 3;
        let base_shape = text_shape_with_cached_layout(content);
        let rotate = Matrix::rotate_deg(45.0);
        let resize = Matrix::scale((1.5, 1.0));
        let mut modifier = rotate;
        modifier.pre_concat(&resize);
        assert!(modifier_changes_text_layout(&base_shape, &modifier));
    }

    #[test]
    fn has_text_decorations_detects_underline() {
        let mut content = sample_text_content();
        content.paragraphs_mut()[0].children_mut()[0].text_decoration =
            Some(skia::textlayout::TextDecoration::UNDERLINE);
        assert!(content.has_text_decorations());
    }

    #[test]
    fn has_text_decorations_false_for_plain_text() {
        let content = sample_text_content();
        assert!(!content.has_text_decorations());
    }

    #[test]
    fn paint_content_for_selrect_borrows_when_bounds_match() {
        let content = sample_text_content();
        let selrect = Rect::from_xywh(10.0, 20.0, 200.0, 100.0);
        match content.paint_content_for_selrect(selrect) {
            Cow::Borrowed(_) => {}
            Cow::Owned(_) => panic!("expected borrowed content"),
        }
    }

    #[test]
    fn paint_content_for_selrect_rebounds_when_size_differs() {
        let content = sample_text_content();
        let selrect = Rect::from_xywh(0.0, 0.0, 300.0, 100.0);
        match content.paint_content_for_selrect(selrect) {
            Cow::Owned(rebound) => {
                assert_eq!(rebound.bounds().width(), 300.0);
                assert!(rebound.layout.needs_update());
            }
            Cow::Borrowed(_) => panic!("expected rebound content"),
        }
    }

    #[test]
    fn layout_paint_origin_set_when_layout_result_applied() {
        let mut content = sample_text_content();
        content.set_xywh(40.0, 60.0, 200.0, 100.0);
        let empty =
            TextContentLayoutResult(vec![], vec![], TextContentSize::new_with_size(200.0, 100.0));
        content.set_layout_from_result(empty, 200.0, 100.0);
        let selrect = Rect::from_xywh(40.0, 60.0, 200.0, 100.0);
        assert_eq!(
            content.cached_layout_paint_anchor(&selrect),
            Point::new(40.0, 60.0)
        );
        assert_eq!(
            content.cached_layout_paint_offset(&selrect),
            Point::new(0.0, 0.0)
        );
    }

    fn gradient_fill() -> shapes::Fill {
        shapes::Fill::LinearGradient(shapes::Gradient::new(
            (0.5, 0.0),
            (0.5, 1.0),
            255,
            1.0,
            &[(skia::Color::RED, 0.0), (skia::Color::BLUE, 1.0)],
        ))
    }

    fn solid_fill() -> shapes::Fill {
        shapes::Fill::Solid(shapes::SolidColor(skia::Color::RED))
    }

    /// A laid-out text shape at 200x100 whose only span has `fills`.
    fn laid_out_text_shape(grow_type: GrowType, fills: Vec<shapes::Fill>) -> Shape {
        let mut paragraph = test_paragraph(&["hello"]);
        paragraph.children_mut()[0].fills = fills;
        let mut content = TextContent::new(Rect::from_xywh(0.0, 0.0, 200.0, 100.0), grow_type);
        content.add_paragraph(paragraph);

        let mut shape = Shape::new(Uuid::nil());
        shape.set_shape_type(shapes::Type::Text(content));
        shape.set_selrect(0.0, 0.0, 200.0, 100.0);
        shape
    }

    /// A laid-out 200x100 text at the origin with one "hello" paragraph.
    fn list_text_shape(
        grow_type: GrowType,
        direction: TextDirection,
        list_style_type: ListStyleType,
    ) -> Shape {
        let mut paragraph = test_paragraph(&["hello"]).with_list_style_type(list_style_type);
        paragraph.text_direction = direction;
        let mut content = TextContent::new(Rect::from_xywh(0.0, 0.0, 200.0, 100.0), grow_type);
        content.add_paragraph(paragraph);

        let mut shape = Shape::new(Uuid::nil());
        shape.set_shape_type(shapes::Type::Text(content));
        shape.set_selrect(0.0, 0.0, 200.0, 100.0);
        shape
    }

    #[test]
    fn extrect_holds_the_painted_marker_when_vertically_aligned() {
        let mut resources = RenderResources::try_new_headless().expect("headless resources");
        let _guard = TestRenderResourcesGuard::install(&mut resources);
        for valign in [VerticalAlign::Center, VerticalAlign::Bottom] {
            let mut shape =
                list_text_shape(GrowType::Fixed, TextDirection::LTR, ListStyleType::Disc);
            shape.set_vertical_align(valign);

            let content = shape.get_text_content().clone();
            let mut builders = content.paragraph_builder_group_from_text(None);
            let layout = calculate_text_layout_data(&shape, &content, &mut builders, true);
            let marker = layout.paragraphs[0]
                .marker
                .as_ref()
                .expect("disc paragraph has a marker")
                .rect();

            let extrect = text_extrect(&shape);
            assert!(
                extrect.left() <= marker.left()
                    && extrect.top() <= marker.top()
                    && extrect.right() >= marker.right()
                    && extrect.bottom() >= marker.bottom(),
                "{valign:?}: {marker:?} outside {extrect:?}"
            );
            // With top alignment the marker would sit near y = 0.
            assert!(marker.top() > 10.0, "{valign:?}: {marker:?}");
        }
    }

    fn text_extrect(shape: &Shape) -> Rect {
        shape
            .get_text_content()
            .calculate_bounds(shape, false)
            .to_rect()
    }

    // Font size 14: a gap of 4.62 and a radius of 2.24.
    const MARKER_REACH: f32 = 4.62 + 2.0 * 2.24;

    #[test]
    fn extrect_includes_a_list_marker_before_the_text() {
        let mut resources = RenderResources::try_new_headless().expect("headless resources");
        let _guard = TestRenderResourcesGuard::install(&mut resources);
        for grow_type in [GrowType::Fixed, GrowType::AutoHeight, GrowType::AutoWidth] {
            let shape = list_text_shape(grow_type, TextDirection::LTR, ListStyleType::Disc);
            let extrect = text_extrect(&shape);
            assert!(
                extrect.left() <= -MARKER_REACH + 0.01,
                "{grow_type:?}: {extrect:?}"
            );
            assert_eq!(shape.selrect().left(), 0.0);
        }
    }

    #[test]
    fn extrect_includes_an_rtl_list_marker_after_the_text() {
        let mut resources = RenderResources::try_new_headless().expect("headless resources");
        let _guard = TestRenderResourcesGuard::install(&mut resources);
        let shape = list_text_shape(GrowType::Fixed, TextDirection::RTL, ListStyleType::Disc);
        let extrect = text_extrect(&shape);
        assert!(
            extrect.right() >= 200.0 + MARKER_REACH - 0.01,
            "{extrect:?}"
        );
    }

    #[test]
    fn extrect_of_plain_text_stays_inside_the_text_box() {
        let mut resources = RenderResources::try_new_headless().expect("headless resources");
        let _guard = TestRenderResourcesGuard::install(&mut resources);
        let shape = list_text_shape(GrowType::Fixed, TextDirection::LTR, ListStyleType::None);
        let extrect = text_extrect(&shape);
        assert!(extrect.left() >= 0.0, "{extrect:?}");
    }

    #[test]
    fn extrect_grows_when_bullets_are_turned_on() {
        let mut resources = RenderResources::try_new_headless().expect("headless resources");
        let _guard = TestRenderResourcesGuard::install(&mut resources);
        let mut shape = list_text_shape(GrowType::Fixed, TextDirection::LTR, ListStyleType::None);
        assert!(text_extrect(&shape).left() >= 0.0);

        let selrect = shape.selrect;
        if let shapes::Type::Text(content) = &mut shape.shape_type {
            let paragraph = content.paragraphs_mut()[0]
                .clone()
                .with_list_style_type(ListStyleType::Disc);
            content.paragraphs_mut()[0] = paragraph;
            content.update_layout(selrect);
        }

        assert!(text_extrect(&shape).left() <= -MARKER_REACH + 0.01);
    }

    /// Whether resizing `shape` to `width`x`height`, with no content change,
    /// rebuilt its cached Skia paragraphs.
    fn resize_rebuilds_paragraphs(shape: &mut Shape, width: f32, height: f32) -> bool {
        let before = Rc::clone(&shape.get_text_content().layout.paragraphs);
        assert!(!before.is_empty(), "the shape should be laid out");
        shape.set_selrect(0.0, 0.0, width, height);
        !Rc::ptr_eq(&before, &shape.get_text_content().layout.paragraphs)
    }

    // Gradient and image shaders are built into the cached paragraphs against
    // the box size, so a new box size must rebuild them.

    #[test]
    fn resizing_a_fixed_text_height_rebuilds_box_relative_fills() {
        let mut resources = RenderResources::try_new_headless().expect("headless resources");
        let _guard = TestRenderResourcesGuard::install(&mut resources);
        let mut shape = laid_out_text_shape(GrowType::Fixed, vec![gradient_fill()]);
        assert!(resize_rebuilds_paragraphs(&mut shape, 200.0, 300.0));
    }

    #[test]
    fn resizing_an_auto_width_text_rebuilds_box_relative_fills() {
        let mut resources = RenderResources::try_new_headless().expect("headless resources");
        let _guard = TestRenderResourcesGuard::install(&mut resources);
        let mut shape = laid_out_text_shape(GrowType::AutoWidth, vec![gradient_fill()]);
        assert!(resize_rebuilds_paragraphs(&mut shape, 400.0, 300.0));
    }

    #[test]
    fn resizing_a_fixed_text_height_keeps_the_cache_for_solid_fills() {
        let mut resources = RenderResources::try_new_headless().expect("headless resources");
        let _guard = TestRenderResourcesGuard::install(&mut resources);
        let mut shape = laid_out_text_shape(GrowType::Fixed, vec![solid_fill()]);
        assert!(!resize_rebuilds_paragraphs(&mut shape, 200.0, 300.0));
    }

    #[test]
    fn cached_layout_paint_offset_tracks_selrect_move() {
        let mut content = sample_text_content();
        content.layout_paint_origin = Some(Point::new(10.0, 20.0));
        // Simulate a move clone: bounds follow the new selrect, origin stays.
        content.set_xywh(110.0, 220.0, 200.0, 100.0);
        let selrect = Rect::from_xywh(110.0, 220.0, 200.0, 100.0);
        let offset = content.cached_layout_paint_offset(&selrect);
        assert_eq!(offset, Point::new(100.0, 200.0));
        assert_eq!(
            content.cached_layout_paint_anchor(&selrect),
            Point::new(10.0, 20.0)
        );
    }

    #[test]
    fn cached_layout_paint_offset_zero_without_origin() {
        let content = sample_text_content();
        let selrect = Rect::from_xywh(50.0, 75.0, 200.0, 100.0);
        assert_eq!(
            content.cached_layout_paint_offset(&selrect),
            Point::new(0.0, 0.0)
        );
        assert_eq!(
            content.cached_layout_paint_anchor(&selrect),
            Point::new(50.0, 75.0)
        );
    }

    #[test]
    fn layout_paint_origin_survives_bounds_transform_on_clone() {
        let mut content = sample_text_content();
        content.set_xywh(10.0, 20.0, 200.0, 100.0);
        content.layout_paint_origin = Some(Point::new(10.0, 20.0));
        content.layout.paragraphs = Rc::new(vec![vec![]]);
        content.layout_width = Some(200.0);
        content.layout_version = 1;
        content.content_version = 1;

        let mut moved = content.clone();
        let mut move_matrix = Matrix::new_identity();
        move_matrix.set_translate_x(50.0);
        move_matrix.set_translate_y(30.0);
        moved.transform(&move_matrix);

        assert_eq!(moved.bounds().x(), 60.0);
        assert_eq!(moved.bounds().y(), 50.0);
        assert!(Rc::ptr_eq(
            &content.layout.paragraphs,
            &moved.layout.paragraphs
        ));
        let selrect = Rect::from_xywh(60.0, 50.0, 200.0, 100.0);
        assert_eq!(
            moved.cached_layout_paint_anchor(&selrect),
            Point::new(10.0, 20.0)
        );
        assert_eq!(
            moved.cached_layout_paint_offset(&selrect),
            Point::new(50.0, 30.0)
        );
    }

    #[test]
    fn layout_clone_shares_skia_paragraphs() {
        let mut layout = TextContentLayout::new();
        layout.paragraphs = Rc::new(vec![vec![]]);
        let cloned = layout.clone();
        assert!(Rc::ptr_eq(&layout.paragraphs, &cloned.paragraphs));
        assert!(cloned.paragraph_builders.is_empty());
    }

    #[test]
    fn layout_clear_empties_paragraphs() {
        let mut layout = TextContentLayout::new();
        layout.paragraphs = Rc::new(vec![vec![]]);
        layout.clear();
        assert!(layout.needs_update());
    }

    /// A laid-out 200x100 text at the origin with one paragraph of `text`.
    fn plain_text_shape(grow_type: GrowType, text: &str) -> Shape {
        let mut content = TextContent::new(Rect::from_xywh(0.0, 0.0, 200.0, 100.0), grow_type);
        content.add_paragraph(test_paragraph(&[text]));

        let mut shape = Shape::new(Uuid::nil());
        shape.set_shape_type(shapes::Type::Text(content));
        shape.set_selrect(0.0, 0.0, 200.0, 100.0);
        shape
    }

    fn auto_width_of(text: &str) -> f32 {
        let mut content =
            TextContent::new(Rect::from_xywh(0.0, 0.0, 200.0, 100.0), GrowType::AutoWidth);
        content.add_paragraph(test_paragraph(&[text]));
        content
            .update_layout(Rect::from_xywh(0.0, 0.0, 200.0, 100.0))
            .width
    }

    #[test]
    fn auto_width_includes_trailing_spaces() {
        let mut resources = RenderResources::try_new_headless().expect("headless resources");
        let _guard = TestRenderResourcesGuard::install(&mut resources);
        let trimmed = auto_width_of("hello");
        let with_spaces = auto_width_of("hello   ");
        assert!(
            with_spaces > trimmed + 3.0,
            "trimmed: {trimmed}, with spaces: {with_spaces}"
        );
    }

    fn set_width_sizing(shape: &mut Shape, h_sizing: shapes::Sizing) {
        shape.set_flex_layout_child_data(
            0.0,
            0.0,
            0.0,
            0.0,
            h_sizing,
            shapes::Sizing::Fix,
            None,
            None,
            None,
            None,
            None,
            false,
            None,
        );
    }

    /// A one-line auto-width text laid out in a `box_width` wide box.
    fn auto_width_text(
        align: TextAlign,
        direction: TextDirection,
        h_sizing: shapes::Sizing,
        box_width: f32,
    ) -> Shape {
        let mut paragraph = test_paragraph(&["hello"]);
        paragraph.text_align = align;
        paragraph.text_direction = direction;
        paragraph.children_mut()[0].text_direction = direction;
        let bounds = Rect::from_xywh(0.0, 0.0, box_width, 100.0);
        let mut content = TextContent::new(bounds, GrowType::AutoWidth);
        content.add_paragraph(paragraph);

        let mut shape = Shape::new(Uuid::nil());
        set_width_sizing(&mut shape, h_sizing);
        shape.set_shape_type(shapes::Type::Text(content));
        shape.set_selrect(0.0, 0.0, box_width, 100.0);
        shape
    }

    /// Left edge and width of the first laid-out line.
    fn first_line(shape: &Shape) -> (f32, f32) {
        let paragraphs = &shape.get_text_content().layout.paragraphs;
        let line = &paragraphs[0][0].get_line_metrics()[0];
        (line.left as f32, line.width as f32)
    }

    fn assert_close(actual: f32, expected: f32) {
        assert!(
            (actual - expected).abs() < 0.5,
            "got {actual}, expected {expected}"
        );
    }

    #[test]
    fn auto_width_counts_leading_and_trailing_spaces_alike() {
        let mut resources = RenderResources::try_new_headless().expect("headless resources");
        let _guard = TestRenderResourcesGuard::install(&mut resources);
        let leading = auto_width_of("   hello");
        let trailing = auto_width_of("hello   ");
        assert!(
            (leading - trailing).abs() < 1.0,
            "leading: {leading}, trailing: {trailing}"
        );
    }

    #[test]
    fn extrect_includes_trailing_spaces() {
        let mut resources = RenderResources::try_new_headless().expect("headless resources");
        let _guard = TestRenderResourcesGuard::install(&mut resources);
        for grow_type in [GrowType::Fixed, GrowType::AutoHeight] {
            let trimmed = text_extrect(&plain_text_shape(grow_type, "hello"));
            let with_spaces = text_extrect(&plain_text_shape(grow_type, "hello   "));
            assert!(
                with_spaces.right() > trimmed.right() + 3.0,
                "{grow_type:?}: trimmed {trimmed:?}, with spaces {with_spaces:?}"
            );
        }
    }

    /// A laid-out fixed or auto-height text, `width` wide, with one paragraph of `text`.
    fn laid_out_content(grow_type: GrowType, text: &str, width: f32) -> TextContent {
        let selrect = Rect::from_xywh(0.0, 0.0, width, 100.0);
        let mut content = TextContent::new(selrect, grow_type);
        content.add_paragraph(test_paragraph(&[text]));
        content.update_layout(selrect);
        content
    }

    #[test]
    fn export_bounds_hold_a_text_that_was_never_in_view() {
        let mut resources = RenderResources::try_new_headless().expect("headless resources");
        let _guard = TestRenderResourcesGuard::install(&mut resources);
        for grow_type in [GrowType::Fixed, GrowType::AutoHeight, GrowType::AutoWidth] {
            let mut pool = crate::state::ShapesPool::new();
            pool.initialize(1);
            let id = Uuid::new_v4();
            let shape = pool.add_shape(id);
            shape.set_selrect(3000.0, 3000.0, 3200.0, 3100.0);
            let content = TextContent::new(shape.selrect(), grow_type);
            shape.set_shape_type(shapes::Type::Text(content));
            // An upload reads the bounds before the text has its paragraphs.
            pool.get(&id).expect("text").extrect(&pool, 1.0);
            pool.get_mut(&id)
                .expect("text")
                .add_paragraph(test_paragraph(&["HOLA"]))
                .expect("paragraph");

            pool.with_export_root(&id, |tree| {
                let bounds = tree.get(&id).expect("text").export_root_bounds(tree, 1.0);
                assert!(
                    bounds.width() > 10.0 && bounds.height() > 5.0,
                    "{grow_type:?}: {bounds:?}"
                );
            });
        }
    }

    /// Glyphs Skia paints for each paragraph of `builders` laid out at `width`.
    fn painted_glyphs(builders: &mut [ParagraphBuilderGroup], width: f32) -> Vec<usize> {
        build_paragraphs_from_paragraph_builders(builders, width, false)
            .into_iter()
            .flatten()
            .map(|mut paragraph| {
                let mut count = 0;
                paragraph.visit(|_, info| {
                    if let Some(info) = info {
                        count += info.count();
                    }
                });
                count
            })
            .collect()
    }

    fn hello_width() -> f32 {
        let content = laid_out_content(GrowType::AutoWidth, "hello", 200.0);
        content.size.width
    }

    #[test]
    fn trailing_spaces_are_painted() {
        let mut resources = RenderResources::try_new_headless().expect("headless resources");
        let _guard = TestRenderResourcesGuard::install(&mut resources);
        for grow_type in [GrowType::Fixed, GrowType::AutoHeight, GrowType::AutoWidth] {
            let content = laid_out_content(grow_type, "hello   ", 200.0);
            let mut builders = content.paragraph_builder_group_from_text(None);
            let width = content.get_width(200.0);
            assert_eq!(
                painted_glyphs(&mut builders, width),
                vec![8],
                "{grow_type:?}"
            );
        }
    }

    #[test]
    fn trailing_spaces_are_painted_by_strokes() {
        let mut resources = RenderResources::try_new_headless().expect("headless resources");
        let _guard = TestRenderResourcesGuard::install(&mut resources);
        let content = laid_out_content(GrowType::Fixed, "hello   ", 200.0);
        let mut stroke = shapes::Stroke::new_center_stroke(
            1.0,
            shapes::StrokeStyle::Solid,
            None,
            None,
            None,
            None,
        );
        stroke.fill = solid_fill();
        let (mut builders, _) = crate::render::text::stroke_paragraph_builder_group_from_text(
            &content,
            &stroke,
            &content.bounds(),
            None,
        );
        assert_eq!(painted_glyphs(&mut builders, 200.0), vec![8]);
    }

    #[test]
    fn a_paragraph_of_only_spaces_is_painted() {
        let mut resources = RenderResources::try_new_headless().expect("headless resources");
        let _guard = TestRenderResourcesGuard::install(&mut resources);
        let content = laid_out_content(GrowType::Fixed, "   ", 200.0);
        let mut builders = content.paragraph_builder_group_from_text(None);
        assert_eq!(painted_glyphs(&mut builders, 200.0), vec![3]);
    }

    #[test]
    fn only_paragraphs_ending_in_whitespace_get_an_anchor() {
        let mut resources = RenderResources::try_new_headless().expect("headless resources");
        let _guard = TestRenderResourcesGuard::install(&mut resources);
        let selrect = Rect::from_xywh(0.0, 0.0, 200.0, 100.0);
        let mut content = TextContent::new(selrect, GrowType::Fixed);
        for text in ["hello   ", "   hello", "", "hello\t"] {
            content.add_paragraph(test_paragraph(&[text]));
        }
        content.update_layout(selrect);
        assert_eq!(
            *content.trailing_space_anchors(),
            vec![true, false, false, true]
        );
    }

    #[test]
    fn no_anchor_when_it_would_wrap_onto_its_own_line() {
        let mut resources = RenderResources::try_new_headless().expect("headless resources");
        let _guard = TestRenderResourcesGuard::install(&mut resources);
        let width = hello_width();
        for grow_type in [GrowType::Fixed, GrowType::AutoHeight] {
            let trimmed = laid_out_content(grow_type, "hello", width);
            let content = laid_out_content(grow_type, "hello   ", width);
            assert_eq!(
                *content.trailing_space_anchors(),
                vec![false],
                "{grow_type:?}"
            );
            assert_eq!(content.size.height, trimmed.size.height, "{grow_type:?}");
        }
    }

    #[test]
    fn trailing_space_anchor_keeps_the_height() {
        let mut resources = RenderResources::try_new_headless().expect("headless resources");
        let _guard = TestRenderResourcesGuard::install(&mut resources);
        for grow_type in [GrowType::Fixed, GrowType::AutoHeight, GrowType::AutoWidth] {
            let trimmed = laid_out_content(grow_type, "hello", 200.0);
            let content = laid_out_content(grow_type, "hello   ", 200.0);
            assert_eq!(
                *content.trailing_space_anchors(),
                vec![true],
                "{grow_type:?}"
            );
            assert_eq!(content.size.height, trimmed.size.height, "{grow_type:?}");
        }
    }

    #[test]
    fn caret_past_a_trailing_space_anchor_stays_at_the_text_end() {
        let mut resources = RenderResources::try_new_headless().expect("headless resources");
        let _guard = TestRenderResourcesGuard::install(&mut resources);
        let content = laid_out_content(GrowType::Fixed, "hello   ", 200.0);
        let position = content
            .get_caret_position_from_shape_coords(&Point::new(190.0, 5.0))
            .expect("caret position");
        assert_eq!(position.offset, 8);
    }

    #[test]
    fn auto_width_text_with_fill_width_centers_in_its_box() {
        let mut resources = RenderResources::try_new_headless().expect("headless resources");
        let _guard = TestRenderResourcesGuard::install(&mut resources);
        let shape = auto_width_text(
            TextAlign::Center,
            TextDirection::LTR,
            shapes::Sizing::Fill,
            300.0,
        );

        let (left, width) = first_line(&shape);
        assert!(width < 100.0, "line width {width}");
        assert_close(left, (300.0 - width) / 2.0);
    }

    #[test]
    fn auto_width_text_with_fill_width_aligns_right_in_its_box() {
        let mut resources = RenderResources::try_new_headless().expect("headless resources");
        let _guard = TestRenderResourcesGuard::install(&mut resources);
        let shape = auto_width_text(
            TextAlign::Right,
            TextDirection::LTR,
            shapes::Sizing::Fill,
            300.0,
        );

        let (left, width) = first_line(&shape);
        assert_close(left + width, 300.0);
    }

    #[test]
    fn rtl_auto_width_text_with_fill_width_follows_its_alignment() {
        let mut resources = RenderResources::try_new_headless().expect("headless resources");
        let _guard = TestRenderResourcesGuard::install(&mut resources);
        for (align, expected_left) in [(TextAlign::Left, Some(0.0)), (TextAlign::Right, None)] {
            // The sizing arrives after the text type, as a later layout update.
            let mut shape = auto_width_text(align, TextDirection::RTL, shapes::Sizing::Fix, 300.0);
            set_width_sizing(&mut shape, shapes::Sizing::Fill);
            shape.set_selrect(0.0, 0.0, 300.0, 100.0);

            let (left, width) = first_line(&shape);
            match expected_left {
                Some(expected) => assert_close(left, expected),
                None => assert_close(left + width, 300.0),
            }
        }
    }

    #[test]
    fn auto_width_text_without_fill_lays_out_at_its_measured_width() {
        let mut resources = RenderResources::try_new_headless().expect("headless resources");
        let _guard = TestRenderResourcesGuard::install(&mut resources);
        for direction in [TextDirection::LTR, TextDirection::RTL] {
            // A box wider than the text, as while deleting characters before
            // it shrinks.
            let shape = auto_width_text(TextAlign::Center, direction, shapes::Sizing::Fix, 300.0);

            let (left, _) = first_line(&shape);
            assert_close(left, 0.0);
        }
    }

    #[test]
    fn auto_width_text_with_fill_width_keeps_its_measured_size() {
        let mut resources = RenderResources::try_new_headless().expect("headless resources");
        let _guard = TestRenderResourcesGuard::install(&mut resources);
        let fill = auto_width_text(
            TextAlign::Center,
            TextDirection::LTR,
            shapes::Sizing::Fill,
            300.0,
        );
        let fix = auto_width_text(
            TextAlign::Center,
            TextDirection::LTR,
            shapes::Sizing::Fix,
            300.0,
        );
        let fill_text = fill.get_text_content();

        assert_close(fill_text.width(), fix.get_text_content().width());
        let rect = fill_text.content_rect(&fill.selrect(), VerticalAlign::Top);
        assert_close(rect.width(), 300.0);
    }

    #[test]
    fn resizing_the_width_of_a_fill_auto_width_text_changes_its_layout() {
        let mut resources = RenderResources::try_new_headless().expect("headless resources");
        let _guard = TestRenderResourcesGuard::install(&mut resources);
        let fill = auto_width_text(
            TextAlign::Center,
            TextDirection::LTR,
            shapes::Sizing::Fill,
            300.0,
        );
        let fix = auto_width_text(
            TextAlign::Center,
            TextDirection::LTR,
            shapes::Sizing::Fix,
            300.0,
        );
        let wider = Matrix::scale((2.0, 1.0));

        assert!(modifier_changes_text_layout(&fill, &wider));
        assert!(!modifier_changes_text_layout(&fix, &wider));
    }
}
