//! Paints laid-out text through a [`TextWarp`].
//!
//! Each glyph run is drawn as one RSXform text blob with the paint of its
//! style run, so fills, strokes, masks and exports all follow the warp. A
//! paint with a shader is drawn glyph by glyph through a matrix instead, so
//! gradients and images bend with the glyphs. Glyphs of one cluster move as
//! one piece, so combining marks stay on their base. An envelope bends glyph
//! shapes, so its glyphs are drawn as bent outlines (kept between paints),
//! or flat through one matrix when it is a perspective. Glyphs with no
//! outline (color emoji) go through the warp's local affine map.
//! Decorations and list markers are bent as outlines.

use std::ops::Range;

use skia_safe::{
    self as skia,
    textlayout::{paragraph::VisitorInfo, Paragraph},
    Canvas, Paint, RSXform, TextBlobBuilder,
};

use crate::math::{Point, Vector};
use crate::shapes::{
    ListMarker, ParagraphLayout, TextDecorationSegment, TextWarp, DEFAULT_TOLERANCE,
};

/// Where a laid-out text sits in flat coordinates: the flat point the warp
/// origin stands for, and the flat box an envelope is framed with (around
/// the anchor).
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct WarpFrame {
    pub anchor: Point,
    pub flat_box: skia::Rect,
}

impl WarpFrame {
    /// Frame of `paragraphs`, given in order with their top-left origins,
    /// one entry per paragraph. The anchor is the text's left edge on the
    /// first line's baseline.
    ///
    /// With `fill` (an envelope), the box runs from the left of the first
    /// glyph to the right of the last one, and from the cap height of the
    /// first line to the baseline of the last one, grown to hold any ink
    /// past them (ascenders, accents, descenders). Capitals then fill the
    /// envelope and no glyph leaves it. Without glyphs or `fill`, the box is
    /// the layout box.
    pub fn new<'a>(
        paragraphs: impl IntoIterator<Item = (&'a mut Paragraph, Point)>,
        fill: bool,
    ) -> Option<Self> {
        let mut anchor: Option<Point> = None;
        let mut layout_box: Option<skia::Rect> = None;
        let mut last_baseline = 0.0;
        let mut cap_height: f32 = 0.0;
        let mut ink: Option<skia::Rect> = None;

        for (paragraph, origin) in paragraphs {
            let lines = paragraph.get_line_metrics();
            let first_baseline = lines
                .first()
                .map(|line| line.baseline as f32)
                .unwrap_or_else(|| paragraph.alphabetic_baseline());
            last_baseline = origin.y
                + lines
                    .last()
                    .map(|line| line.baseline as f32)
                    .unwrap_or(first_baseline);
            let first_paragraph = anchor.is_none();
            if first_paragraph {
                anchor = Some(Point::new(origin.x, origin.y + first_baseline));
            }
            let rect = skia::Rect::from_xywh(
                origin.x,
                origin.y,
                paragraph.max_width(),
                paragraph.height(),
            );
            layout_box = Some(match layout_box {
                Some(mut joined) => {
                    joined.join(rect);
                    joined
                }
                None => rect,
            });

            if fill {
                paragraph.visit(|line, info| {
                    let Some(info) = info else {
                        return;
                    };
                    let font = info.font();
                    if first_paragraph && line == 0 {
                        cap_height = cap_height.max(font.metrics().1.cap_height);
                    }
                    let glyphs = info.glyphs();
                    let mut bounds = vec![skia::Rect::default(); glyphs.len()];
                    font.get_bounds(glyphs, &mut bounds, None);
                    for (bounds, position) in bounds.iter().zip(info.positions()) {
                        if bounds.is_empty() {
                            continue;
                        }
                        let glyph = bounds.with_offset(origin + info.origin() + *position);
                        ink = Some(match ink {
                            Some(mut joined) => {
                                joined.join(glyph);
                                joined
                            }
                            None => glyph,
                        });
                    }
                });
            }
        }

        let anchor = anchor?;
        let flat_box = match ink {
            Some(ink) if cap_height > 0.0 => skia::Rect::from_ltrb(
                ink.left,
                ink.top.min(anchor.y - cap_height),
                ink.right,
                ink.bottom.max(last_baseline),
            ),
            _ => layout_box?,
        };
        Some(Self {
            anchor,
            flat_box: flat_box.with_offset((-anchor.x, -anchor.y)),
        })
    }

    /// The frame of a block laid out at the origin, moved to `origin`.
    pub fn at(&self, origin: Point) -> Self {
        Self {
            anchor: self.anchor + Vector::new(origin.x, origin.y),
            flat_box: self.flat_box,
        }
    }
}

/// One cluster of glyphs of a laid-out block, in block coordinates.
#[derive(Debug, Clone, Copy)]
pub struct GlyphCluster {
    /// Origin of the cluster's first glyph, on its baseline.
    pub origin: Point,
    pub advance: f32,
    /// Ink bounds of the cluster's glyphs.
    pub ink: skia::Rect,
}

/// Glyph clusters of `paragraphs`, given with their top-left origins.
pub fn glyph_clusters<'a>(
    paragraphs: impl IntoIterator<Item = (&'a mut Paragraph, Point)>,
) -> Vec<GlyphCluster> {
    let mut clusters = Vec::new();
    for (paragraph, origin) in paragraphs {
        paragraph.visit(|_, info| {
            let Some(info) = info else {
                return;
            };
            let run_origin = origin + info.origin();
            let positions = info.positions();
            let mut bounds = vec![skia::Rect::default(); info.glyphs().len()];
            info.font().get_bounds(info.glyphs(), &mut bounds, None);
            for_each_cluster(info, |range, advance| {
                let origin = run_origin + positions[range.start];
                let ink = range
                    .filter(|&i| !bounds[i].is_empty())
                    .map(|i| bounds[i].with_offset(run_origin + positions[i]))
                    .reduce(|mut joined, rect| {
                        joined.join(rect);
                        joined
                    });
                if let Some(ink) = ink {
                    clusters.push(GlyphCluster {
                        origin,
                        advance,
                        ink,
                    });
                }
            });
        });
    }
    clusters
}

/// Bounds of `clusters` once warped: each placed cluster moved onto a curve,
/// or bent into an envelope. Clusters hidden past an open end are left out.
pub fn warped_clusters_bounds(
    clusters: &[GlyphCluster],
    frame: &WarpFrame,
    warp: &TextWarp,
) -> Option<skia::Rect> {
    let warp = warp.framed(frame.flat_box);
    clusters
        .iter()
        .filter_map(|cluster| {
            if warp.bends_glyphs() {
                return Some(warp.bend_rect(cluster.ink, frame.anchor));
            }
            let flat = cluster.origin - frame.anchor;
            let xform = warp.glyph_xform(flat.x, flat.y, cluster.advance)?;
            let mut corners = cluster.ink.to_quad(None);
            glyph_matrix(&xform, cluster.origin).map_points_inplace(&mut corners);
            Some(skia::Rect::bounds_or_empty(&corners))
        })
        .reduce(|mut joined, rect| {
            joined.join(rect);
            joined
        })
}

/// Calls `f` with the glyph range and advance of each cluster of the run.
fn for_each_cluster(info: &VisitorInfo, mut f: impl FnMut(Range<usize>, f32)) {
    let glyphs = info.glyphs();
    let clusters = info.utf8_starts();
    let mut advances = vec![0.0; glyphs.len()];
    info.font().get_widths(glyphs, &mut advances);

    let mut start = 0;
    while start < glyphs.len() {
        let cluster = clusters.get(start);
        let mut end = start + 1;
        while end < glyphs.len() && clusters.get(end) == cluster {
            end += 1;
        }
        f(start..end, advances[start..end].iter().sum());
        start = end;
    }
}

/// Bent outlines of the glyphs of an envelope text, kept between paints.
#[derive(Debug, Clone, Default)]
pub struct BentGlyphs {
    key: Option<BentKey>,
    glyphs: Vec<BentGlyph>,
}

#[derive(Debug, Clone, Copy, PartialEq)]
struct BentKey {
    version: u64,
    tolerance: f32,
    flat_box: skia::Rect,
}

#[derive(Debug, Clone)]
struct BentGlyph {
    glyph: skia::GlyphId,
    size: f32,
    flat: Point,
    path: Option<skia::Path>,
}

impl BentGlyphs {
    /// Moves the kept outlines with a text moved by `delta`.
    pub fn translate(&mut self, delta: Vector) {
        for glyph in &mut self.glyphs {
            if let Some(path) = &mut glyph.path {
                *path = path.with_offset(delta);
            }
        }
    }

    fn start(&mut self, key: BentKey) {
        if self.key != Some(key) {
            self.key = Some(key);
            self.glyphs.clear();
        }
    }

    /// Outline of the `index`th glyph painted, `glyph` at `flat`, bent.
    /// `None` for a glyph with no outline.
    fn get(
        &mut self,
        index: usize,
        font: &skia::Font,
        glyph: skia::GlyphId,
        flat: Point,
        warp: &TextWarp,
        tolerance: f32,
    ) -> Option<skia::Path> {
        let size = font.size();
        if let Some(kept) = self.glyphs.get(index) {
            if kept.glyph == glyph && kept.size == size && kept.flat == flat {
                return kept.path.clone();
            }
        }
        let path = font
            .get_path(glyph)
            .map(|outline| warp.warp_path(&outline.with_offset((flat.x, flat.y)), tolerance));
        self.glyphs.truncate(index);
        self.glyphs.push(BentGlyph {
            glyph,
            size,
            flat,
            path: path.clone(),
        });
        path
    }
}

/// Largest distance between a bent outline and its lines, in canvas units,
/// for one device tolerance at the canvas scale. The scale rounds up to a
/// power of two, so close zoom levels reuse bent outlines.
fn device_tolerance(canvas: &Canvas) -> f32 {
    let matrix = canvas.local_to_device_as_3x3();
    let scale = (matrix.scale_x() * matrix.scale_y() - matrix.skew_x() * matrix.skew_y())
        .abs()
        .sqrt();
    if scale > 0.0 && scale.is_finite() {
        DEFAULT_TOLERANCE / 2f32.powf(scale.log2().ceil())
    } else {
        DEFAULT_TOLERANCE
    }
}

/// Paints `paragraphs` through `warp`. `bent` keeps the bent outlines of an
/// envelope for the text at `version` between paints.
pub fn paint_warped_layout(
    canvas: &Canvas,
    paragraphs: &mut [ParagraphLayout],
    frame: &WarpFrame,
    warp: &TextWarp,
    bent: &mut BentGlyphs,
    version: u64,
) {
    let warp = warp.framed(frame.flat_box);
    let warp = warp.as_ref();
    let tolerance = device_tolerance(canvas);
    bent.start(BentKey {
        version,
        tolerance,
        flat_box: frame.flat_box,
    });
    let mut glyph_index = 0;

    for para in paragraphs.iter_mut() {
        let origin = Point::new(para.x, para.y);
        let mut painter = Painter {
            canvas,
            anchor: frame.anchor,
            warp,
            bent: &mut *bent,
            glyph_index: &mut glyph_index,
            tolerance,
        };
        painter.paint_paragraph(&mut para.paragraph, origin);

        if let Some(marker) = &para.marker {
            draw_warped_marker(canvas, marker, frame.anchor, warp);
        }

        for deco in &para.decorations {
            draw_warped_decoration(canvas, deco, frame.anchor, warp, tolerance);
        }
    }
}

struct Painter<'a> {
    canvas: &'a Canvas,
    anchor: Point,
    warp: &'a TextWarp,
    bent: &'a mut BentGlyphs,
    glyph_index: &'a mut usize,
    tolerance: f32,
}

impl Painter<'_> {
    fn paint_paragraph(&mut self, paragraph: &mut Paragraph, origin: Point) {
        let paints = style_paints(paragraph);

        paragraph.visit(|_, info| {
            let Some(info) = info else {
                return;
            };
            let start = info.utf8_starts().first().copied().unwrap_or(0) as usize;
            let Some(paint) = paint_at(&paints, start) else {
                return;
            };
            let run_origin = origin + info.origin();

            if let Some(matrix) = self.warp.projective() {
                let flat: Vec<Point> = info
                    .positions()
                    .iter()
                    .map(|position| run_origin + *position)
                    .collect();
                draw_run_in_perspective(
                    self.canvas,
                    info.font(),
                    info.glyphs(),
                    &flat,
                    &matrix,
                    self.anchor,
                    paint,
                );
                return;
            }

            if self.warp.bends_glyphs() {
                self.paint_bent_run(info, run_origin, paint);
                return;
            }

            let placed = place_glyphs(info, run_origin, self.anchor, self.warp);
            if placed.is_empty() {
                return;
            }
            if bends_paint(paint) {
                draw_glyphs_one_by_one(self.canvas, info.font(), &placed, paint);
            } else {
                draw_glyph_run(self.canvas, info.font(), &placed, paint);
            }
        });
    }

    fn paint_bent_run(&mut self, info: &VisitorInfo, run_origin: Point, paint: &Paint) {
        let font = info.font();
        let mut outline_paint = paint.clone();
        outline_paint.set_anti_alias(true);

        for (glyph, position) in info.glyphs().iter().zip(info.positions()) {
            let flat = run_origin + *position - self.anchor;
            let index = *self.glyph_index;
            *self.glyph_index += 1;
            match self
                .bent
                .get(index, font, *glyph, flat, self.warp, self.tolerance)
            {
                Some(path) => {
                    self.canvas.draw_path(&path, &outline_paint);
                }
                None => {
                    draw_glyph_through_affine(self.canvas, font, *glyph, flat, self.warp, paint)
                }
            }
        }
    }
}

/// A glyph laid on a curve.
pub struct PlacedGlyph {
    pub glyph: skia::GlyphId,
    /// Glyph origin in the flat layout.
    pub flat_origin: Point,
    pub xform: RSXform,
}

/// Glyphs of the run `info` (at `run_origin`) placed on the curve of
/// `warp`, whose origin stands for the flat point `anchor`. Each cluster
/// moves as one piece. Clusters past an open end are left out.
pub fn place_glyphs(
    info: &VisitorInfo,
    run_origin: Point,
    anchor: Point,
    warp: &TextWarp,
) -> Vec<PlacedGlyph> {
    let glyphs = info.glyphs();
    let positions = info.positions();
    let mut placed = Vec::with_capacity(glyphs.len());

    for_each_cluster(info, |range, advance| {
        let base = run_origin + positions[range.start];
        let flat = base - anchor;
        let Some(xform) = warp.glyph_xform(flat.x, flat.y, advance) else {
            return;
        };
        for i in range {
            let flat_origin = run_origin + positions[i];
            let offset = flat_origin - base;
            placed.push(PlacedGlyph {
                glyph: glyphs[i],
                flat_origin,
                xform: RSXform::new(
                    xform.scos,
                    xform.ssin,
                    (
                        xform.tx + xform.scos * offset.x - xform.ssin * offset.y,
                        xform.ty + xform.ssin * offset.x + xform.scos * offset.y,
                    ),
                ),
            });
        }
    });
    placed
}

/// Paint of each style run, keyed by its UTF-8 start.
fn style_paints(paragraph: &Paragraph) -> Vec<(usize, Paint)> {
    let mut paints: Vec<(usize, Paint)> = paragraph
        .get_line_metrics()
        .iter()
        .flat_map(|line| {
            // Style keys are UTF-8 offsets, the line's indices UTF-16 ones:
            // the line only holds its own styles, so take them all.
            line.get_style_metrics(0..usize::MAX)
                .into_iter()
                .map(|(start, metrics)| {
                    let style = metrics.text_style;
                    let paint = if style.has_foreground() {
                        style.foreground()
                    } else {
                        let mut paint = Paint::default();
                        paint.set_color(style.color());
                        paint
                    };
                    (start, paint)
                })
                .collect::<Vec<_>>()
        })
        .collect();
    paints.sort_by_key(|(start, _)| *start);
    paints
}

fn paint_at(paints: &[(usize, Paint)], offset: usize) -> Option<&Paint> {
    paints
        .iter()
        .rev()
        .find(|(start, _)| *start <= offset)
        .or_else(|| paints.first())
        .map(|(_, paint)| paint)
}

/// A paint with a shader (gradient, image) must bend with the glyphs: it is
/// read in the flat layout and each glyph is moved onto the curve. A plain
/// color looks the same either way and takes the faster single blob.
fn bends_paint(paint: &Paint) -> bool {
    paint.shader().is_some()
}

/// Matrix that moves the flat glyph at `flat_origin` to where `xform` puts
/// it on the curve.
pub fn glyph_matrix(xform: &RSXform, flat_origin: Point) -> skia::Matrix {
    let mut matrix = skia::Matrix::new_all(
        xform.scos,
        -xform.ssin,
        xform.tx,
        xform.ssin,
        xform.scos,
        xform.ty,
        0.0,
        0.0,
        1.0,
    );
    matrix.pre_translate((-flat_origin.x, -flat_origin.y));
    matrix
}

fn draw_glyph_run(canvas: &Canvas, font: &skia::Font, placed: &[PlacedGlyph], paint: &Paint) {
    let mut builder = TextBlobBuilder::new();
    let (run_glyphs, run_xforms) = builder.alloc_run_rsxform(font, placed.len());
    for (i, placed) in placed.iter().enumerate() {
        run_glyphs[i] = placed.glyph;
        run_xforms[i] = placed.xform;
    }
    if let Some(blob) = builder.make() {
        canvas.draw_text_blob(&blob, (0.0, 0.0), paint);
    }
}

fn draw_glyphs_one_by_one(
    canvas: &Canvas,
    font: &skia::Font,
    placed: &[PlacedGlyph],
    paint: &Paint,
) {
    for placed in placed {
        draw_glyph_through(
            canvas,
            font,
            placed.glyph,
            placed.flat_origin,
            &glyph_matrix(&placed.xform, placed.flat_origin),
            paint,
        );
    }
}

/// Draws `glyph` at `flat` through `matrix`.
fn draw_glyph_through(
    canvas: &Canvas,
    font: &skia::Font,
    glyph: skia::GlyphId,
    flat: Point,
    matrix: &skia::Matrix,
    paint: &Paint,
) {
    let mut builder = TextBlobBuilder::new();
    builder.alloc_run(font, 1, flat, None)[0] = glyph;
    let Some(blob) = builder.make() else {
        return;
    };
    canvas.save();
    canvas.concat(matrix);
    canvas.draw_text_blob(&blob, (0.0, 0.0), paint);
    canvas.restore();
}

/// Draws a glyph with no outline (a color emoji) at `flat` through the
/// warp's affine map around its middle.
fn draw_glyph_through_affine(
    canvas: &Canvas,
    font: &skia::Font,
    glyph: skia::GlyphId,
    flat: Point,
    warp: &TextWarp,
    paint: &Paint,
) {
    let mut bounds = [skia::Rect::default()];
    font.get_bounds(&[glyph], &mut bounds, None);
    let middle = flat + bounds[0].center();
    draw_glyph_through(canvas, font, glyph, flat, &warp.local_affine(middle), paint);
}

/// Draws a run flat through a perspective `matrix` (from flat coordinates
/// around `anchor`), so fills, images and gradients follow it.
///
/// SVG and PDF keep only the affine part of a canvas matrix, so there the
/// glyph outlines are bent through `matrix` instead.
fn draw_run_in_perspective(
    canvas: &Canvas,
    font: &skia::Font,
    glyphs: &[skia::GlyphId],
    positions: &[Point],
    matrix: &skia::Matrix,
    anchor: Point,
    paint: &Paint,
) {
    let mut to_canvas = *matrix;
    to_canvas.pre_translate((-anchor.x, -anchor.y));

    if canvas.image_info().color_type() == skia::ColorType::Unknown {
        let mut outlines = skia::PathBuilder::new();
        for (glyph, position) in glyphs.iter().zip(positions) {
            if let Some(outline) = font.get_path(*glyph) {
                outlines.add_path(&outline.with_offset(*position), None);
            }
        }
        let mut paint = paint.clone();
        paint.set_anti_alias(true);
        canvas.draw_path(&outlines.detach().with_transform(&to_canvas), &paint);
        return;
    }

    let mut builder = TextBlobBuilder::new();
    let (run_glyphs, run_positions) = builder.alloc_run_pos(font, glyphs.len(), None);
    run_glyphs.copy_from_slice(glyphs);
    run_positions.copy_from_slice(positions);
    let Some(blob) = builder.make() else {
        return;
    };
    canvas.save();
    canvas.concat(&to_canvas);
    canvas.draw_text_blob(&blob, (0.0, 0.0), paint);
    canvas.restore();
}

/// Bends `flat` (in layout coordinates) through the warp.
fn warp_outline(flat: &skia::Path, anchor: Point, warp: &TextWarp, tolerance: f32) -> skia::Path {
    warp.warp_path(&flat.with_offset((-anchor.x, -anchor.y)), tolerance)
}

fn draw_warped_decoration(
    canvas: &Canvas,
    deco: &TextDecorationSegment,
    anchor: Point,
    warp: &TextWarp,
    tolerance: f32,
) {
    let mut paint = deco.text_style.foreground();
    paint.set_anti_alias(true);
    let bar = skia::Path::rect(deco.rect(), None);
    canvas.draw_path(&warp_outline(&bar, anchor, warp, tolerance), &paint);
}

fn draw_warped_marker(canvas: &Canvas, marker: &ListMarker, anchor: Point, warp: &TextWarp) {
    let center = warp.map_point(marker.center - anchor);
    canvas.draw_circle(center, marker.radius, &marker.paint);
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::globals::TestRenderResourcesGuard;
    use crate::math::Rect;
    use crate::render::RenderResources;
    use crate::shapes::{
        calculate_text_layout_data, Fill, FontFamily, FontStyle, Gradient, GrowType,
        Paragraph as TextParagraph, Path, Segment, Shape, SolidColor, TextAlign, TextContent,
        TextDirection, TextLayoutData, TextSpan, Type,
    };
    use crate::uuid::Uuid;

    const SIZE: i32 = 300;

    fn black_text(text: &str) -> TextParagraph {
        text_with_fill(text, Fill::Solid(SolidColor(skia::Color::BLACK)))
    }

    fn text_with_fill(text: &str, fill: Fill) -> TextParagraph {
        paragraph(TextAlign::Left, vec![span(text, fill)])
    }

    fn span(text: &str, fill: Fill) -> TextSpan {
        TextSpan::new(
            text.to_string(),
            FontFamily::new(Uuid::nil(), 400, FontStyle::Normal),
            20.0,
            1.2,
            0.0,
            None,
            None,
            TextDirection::LTR,
            400,
            Uuid::nil(),
            vec![fill],
        )
    }

    fn paragraph(align: TextAlign, spans: Vec<TextSpan>) -> TextParagraph {
        TextParagraph::new(align, TextDirection::LTR, None, None, 1.2, 0.0, spans)
    }

    /// Layout of a 200x40 text at (20, 20) with `paragraph`, warped.
    fn warped_layout(paragraph: TextParagraph, warp: &TextWarp) -> TextLayoutData {
        let selrect = Rect::from_xywh(20.0, 20.0, 200.0, 40.0);
        let mut content = TextContent::new(selrect, GrowType::Fixed);
        content.add_paragraph(paragraph);
        content.set_warp(Some(warp.clone()));
        let mut shape = Shape::new(Uuid::nil());
        shape.set_shape_type(Type::Text(content.clone()));
        shape.set_selrect(20.0, 20.0, 220.0, 60.0);
        let mut builders = content.paragraph_builder_group_from_text(None);
        calculate_text_layout_data(&shape, &content, &mut builders, true)
    }

    /// "hello world" laid on `curve`.
    fn layout_on(curve: Path) -> (TextLayoutData, TextWarp) {
        let warp = TextWarp::new_path(curve, 0.0, false);
        (warped_layout(black_text("hello world"), &warp), warp)
    }

    fn paint(surface: &mut skia::Surface, layout: &mut TextLayoutData, warp: &TextWarp) {
        paint_kept(surface, layout, warp, &mut BentGlyphs::default());
    }

    fn paint_kept(
        surface: &mut skia::Surface,
        layout: &mut TextLayoutData,
        warp: &TextWarp,
        bent: &mut BentGlyphs,
    ) {
        let frame = layout.warp_frame.expect("warp frame");
        paint_warped_layout(
            surface.canvas(),
            &mut layout.paragraphs,
            &frame,
            warp,
            bent,
            0,
        );
    }

    fn vertical_line() -> Path {
        Path::new(vec![
            Segment::MoveTo((150.0, 20.0)),
            Segment::LineTo((150.0, 280.0)),
        ])
    }

    fn ink_in(surface: &mut skia::Surface, area: skia::IRect) -> bool {
        let image = surface.image_snapshot();
        let info = skia::ImageInfo::new_n32_premul((SIZE, SIZE), None);
        let mut pixels = vec![0u8; (SIZE * SIZE * 4) as usize];
        image.read_pixels(
            &info,
            &mut pixels,
            (SIZE * 4) as usize,
            (0, 0),
            skia::image::CachingHint::Allow,
        );
        (area.top..area.bottom)
            .any(|y| (area.left..area.right).any(|x| pixels[((y * SIZE + x) * 4 + 3) as usize] > 0))
    }

    #[test]
    fn anchor_is_the_first_baseline_at_the_text_left() {
        let mut resources = RenderResources::try_new_headless().expect("headless resources");
        let _guard = TestRenderResourcesGuard::install(&mut resources);
        let (layout, _) = layout_on(vertical_line());
        let first = &layout.paragraphs[0];
        let baseline = first.paragraph.get_line_metrics()[0].baseline as f32;
        assert_eq!(
            layout.warp_frame.map(|frame| frame.anchor),
            Some(Point::new(first.x, first.y + baseline))
        );
    }

    #[test]
    fn text_on_a_vertical_line_paints_along_it() {
        let mut resources = RenderResources::try_new_headless().expect("headless resources");
        let _guard = TestRenderResourcesGuard::install(&mut resources);
        let (mut layout, warp) = layout_on(vertical_line());
        let mut surface = skia::surfaces::raster_n32_premul((SIZE, SIZE)).unwrap();
        paint(&mut surface, &mut layout, &warp);

        assert!(ink_in(
            &mut surface,
            skia::IRect::from_ltrb(130, 30, 170, 270)
        ));
        assert!(!ink_in(
            &mut surface,
            skia::IRect::from_ltrb(0, 0, 120, SIZE)
        ));
        assert!(!ink_in(
            &mut surface,
            skia::IRect::from_ltrb(180, 0, SIZE, SIZE)
        ));
    }

    #[test]
    fn glyphs_past_the_end_of_a_short_curve_are_hidden() {
        let mut resources = RenderResources::try_new_headless().expect("headless resources");
        let _guard = TestRenderResourcesGuard::install(&mut resources);
        let short = Path::new(vec![
            Segment::MoveTo((150.0, 20.0)),
            Segment::LineTo((150.0, 60.0)),
        ]);
        let (mut layout, warp) = layout_on(short);
        let mut surface = skia::surfaces::raster_n32_premul((SIZE, SIZE)).unwrap();
        paint(&mut surface, &mut layout, &warp);

        assert!(ink_in(
            &mut surface,
            skia::IRect::from_ltrb(130, 15, 170, 65)
        ));
        assert!(!ink_in(
            &mut surface,
            skia::IRect::from_ltrb(0, 80, SIZE, SIZE)
        ));
    }

    #[test]
    fn text_longer_than_its_curve_stays_on_one_line() {
        let mut resources = RenderResources::try_new_headless().expect("headless resources");
        let _guard = TestRenderResourcesGuard::install(&mut resources);
        let (layout, _) = layout_on(Path::new(vec![
            Segment::MoveTo((150.0, 20.0)),
            Segment::LineTo((150.0, 60.0)),
        ]));

        assert_eq!(layout.paragraphs[0].paragraph.line_number(), 1);
    }

    fn text_shape_on(curve: Path) -> Shape {
        let selrect = Rect::from_xywh(20.0, 20.0, 200.0, 40.0);
        let mut content = TextContent::new(selrect, GrowType::Fixed);
        content.add_paragraph(black_text("hello world"));
        content.set_warp(Some(TextWarp::new_path(curve, 0.0, false)));
        let mut shape = Shape::new(Uuid::nil());
        shape.set_shape_type(Type::Text(content));
        shape.set_selrect(20.0, 20.0, 220.0, 60.0);
        shape
    }

    #[test]
    fn bounds_of_text_on_a_vertical_line_follow_the_line() {
        let mut resources = RenderResources::try_new_headless().expect("headless resources");
        let _guard = TestRenderResourcesGuard::install(&mut resources);
        let shape = text_shape_on(vertical_line());
        let bounds = shape
            .get_text_content()
            .calculate_bounds(&shape, false)
            .to_rect();

        assert!(bounds.height() > 80.0, "{bounds:?}");
        assert!(
            bounds.left() > 120.0 && bounds.right() < 180.0,
            "{bounds:?}"
        );
    }

    #[test]
    fn position_data_of_text_on_a_vertical_line_is_on_the_line() {
        let mut resources = RenderResources::try_new_headless().expect("headless resources");
        let _guard = TestRenderResourcesGuard::install(&mut resources);
        let shape = text_shape_on(vertical_line());
        let position_data =
            crate::shapes::calculate_position_data(&shape, shape.get_text_content(), false);

        assert!(!position_data.is_empty());
        let mut along = Rect::new_empty();
        for data in &position_data {
            assert!(data.x > 120.0 && data.x + data.width < 180.0, "{data:?}");
            along.join(Rect::from_xywh(data.x, data.y, data.width, data.height));
        }
        assert!(along.height() > along.width() * 2.0, "{along:?}");
    }

    #[test]
    fn position_data_of_text_on_an_arc_leaves_the_middle_empty() {
        let mut resources = RenderResources::try_new_headless().expect("headless resources");
        let _guard = TestRenderResourcesGuard::install(&mut resources);
        // Half a circle of radius 100 round (150, 150), over its top.
        let arc = Path::new(vec![
            Segment::MoveTo((50.0, 150.0)),
            Segment::CurveTo(((50.0, 95.0), (95.0, 50.0), (150.0, 50.0))),
            Segment::CurveTo(((205.0, 50.0), (250.0, 95.0), (250.0, 150.0))),
        ]);
        let mut shape = text_shape_on(arc);
        if let Type::Text(content) = &mut shape.shape_type {
            content.paragraphs.clear();
            content.add_paragraph(black_text("hello world hello world hello"));
        }
        let position_data =
            crate::shapes::calculate_position_data(&shape, shape.get_text_content(), false);

        assert!(!position_data.is_empty());
        for data in &position_data {
            let covers_middle = data.x <= 150.0
                && data.x + data.width >= 150.0
                && data.y <= 130.0
                && data.y + data.height >= 130.0;
            assert!(!covers_middle, "{data:?}");
        }
    }

    #[test]
    fn bounds_of_text_on_a_short_line_stop_at_its_end() {
        let mut resources = RenderResources::try_new_headless().expect("headless resources");
        let _guard = TestRenderResourcesGuard::install(&mut resources);
        let shape = laid_out(text_shape_on(Path::new(vec![
            Segment::MoveTo((150.0, 20.0)),
            Segment::LineTo((150.0, 60.0)),
        ])));
        let bounds = shape
            .get_text_content()
            .calculate_bounds(&shape, false)
            .to_rect();

        assert!(bounds.bottom() < 70.0, "{bounds:?}");
    }

    #[test]
    fn rotating_a_text_on_a_curve_turns_its_curve_once() {
        let mut resources = RenderResources::try_new_headless().expect("headless resources");
        let _guard = TestRenderResourcesGuard::install(&mut resources);
        let mut shape = laid_out(text_shape_on(vertical_line()));
        let flat = Point::new(30.0, 0.0);
        let on_page = |shape: &Shape| {
            let local = shape.get_text_content().warp().unwrap().map_point(flat);
            shape.centered_transform().map_point(local)
        };
        let before = on_page(&shape);
        let rotation = skia::Matrix::rotate_deg_pivot(30.0, shape.center());

        shape.apply_transform(&rotation);

        let after = on_page(&shape);
        let expected = rotation.map_point(before);
        assert!(
            (after - expected).length() < 0.5,
            "{after:?} vs {expected:?}"
        );
    }

    fn laid_out(mut shape: Shape) -> Shape {
        let selrect = shape.selrect;
        if let Type::Text(content) = &mut shape.shape_type {
            content.update_layout(selrect);
        }
        shape
    }

    #[test]
    fn click_on_a_bent_glyph_finds_the_flat_caret() {
        let mut resources = RenderResources::try_new_headless().expect("headless resources");
        let _guard = TestRenderResourcesGuard::install(&mut resources);
        let shape = laid_out(text_shape_on(vertical_line()));
        let content = shape.get_text_content();
        let flat = Point::new(45.0, 10.0);

        let bent = content.bend_local_point(&shape, flat);
        let expected = content.get_caret_position_from_shape_coords(&flat).unwrap();
        let found = content
            .get_caret_position_from_editor_coords(&shape, &bent)
            .unwrap();

        // Inversion is sampled, so a point on a glyph edge may land next door.
        assert_eq!(found.paragraph, expected.paragraph);
        assert!(
            found.offset.abs_diff(expected.offset) <= 1,
            "{found:?} vs {expected:?}"
        );
        assert!(expected.offset > 0);
    }

    #[test]
    fn centered_text_on_a_curve_is_edited_where_it_is_painted() {
        let mut resources = RenderResources::try_new_headless().expect("headless resources");
        let _guard = TestRenderResourcesGuard::install(&mut resources);
        // A line twice as long as the box.
        let mut shape = text_shape_on(Path::new(vec![
            Segment::MoveTo((20.0, 100.0)),
            Segment::LineTo((420.0, 100.0)),
        ]));
        if let Type::Text(content) = &mut shape.shape_type {
            content.paragraphs.clear();
            content.add_paragraph(paragraph(
                TextAlign::Center,
                vec![span("hello", Fill::Solid(SolidColor(skia::Color::BLACK)))],
            ));
        }
        let shape = laid_out(shape);
        let content = shape.get_text_content();
        let mut builders = content.paragraph_builder_group_from_text(None);
        let painted = calculate_text_layout_data(&shape, content, &mut builders, true);

        let edited = content.layout.paragraphs[0][0].get_line_metrics()[0].left;
        let painted = painted.paragraphs[0].paragraph.get_line_metrics()[0].left;
        assert!((edited - painted).abs() < 0.5, "{edited} vs {painted}");
    }

    #[test]
    fn selection_rect_bends_along_the_curve() {
        let mut resources = RenderResources::try_new_headless().expect("headless resources");
        let _guard = TestRenderResourcesGuard::install(&mut resources);
        let shape = laid_out(text_shape_on(vertical_line()));
        let content = shape.get_text_content();

        let bent = content
            .bend_local_rect(&shape, Rect::from_xywh(0.0, 0.0, 100.0, 20.0))
            .unwrap();
        let bounds = bent.bounds();
        assert!(bounds.height() > bounds.width() * 2.0, "{bounds:?}");
    }

    #[test]
    fn flat_text_has_no_bent_selection() {
        let mut resources = RenderResources::try_new_headless().expect("headless resources");
        let _guard = TestRenderResourcesGuard::install(&mut resources);
        let selrect = Rect::from_xywh(20.0, 20.0, 200.0, 40.0);
        let mut content = TextContent::new(selrect, GrowType::Fixed);
        content.add_paragraph(black_text("hello"));
        let mut shape = Shape::new(Uuid::nil());
        shape.set_shape_type(Type::Text(content));
        shape.set_selrect(20.0, 20.0, 220.0, 60.0);
        let shape = laid_out(shape);

        assert!(shape
            .get_text_content()
            .bend_local_rect(&shape, Rect::from_xywh(0.0, 0.0, 10.0, 10.0))
            .is_none());
    }

    #[test]
    fn glyph_matrix_moves_the_flat_glyph_onto_its_spot() {
        let xform = skia::RSXform::new(0.0, 1.0, (150.0, 40.0));
        let matrix = glyph_matrix(&xform, Point::new(60.0, 30.0));

        assert_eq!(
            matrix.map_point(Point::new(60.0, 30.0)),
            Point::new(150.0, 40.0)
        );
        // One unit along the flat baseline goes one unit down the curve.
        let step = matrix.map_point(Point::new(61.0, 30.0));
        assert!((step.x - 150.0).abs() < 1e-4 && (step.y - 41.0).abs() < 1e-4);
    }

    #[test]
    fn a_non_latin_text_keeps_each_of_its_colors() {
        let mut resources = RenderResources::try_new_headless().expect("headless resources");
        let _guard = TestRenderResourcesGuard::install(&mut resources);
        let first = "привет ";
        let text = paragraph(
            TextAlign::Left,
            vec![
                span(first, Fill::Solid(SolidColor(skia::Color::BLACK))),
                span("мир", Fill::Solid(SolidColor(skia::Color::RED))),
            ],
        );
        let layout = warped_layout(text, &TextWarp::new_path(vertical_line(), 0.0, false));

        let paints = style_paints(&layout.paragraphs[0].paragraph);
        let paint = paint_at(&paints, first.len()).expect("a paint");
        assert_eq!(paint.color(), skia::Color::RED);
    }

    #[test]
    fn only_paints_with_a_shader_bend() {
        let mut solid = Paint::default();
        solid.set_color(skia::Color::BLACK);
        assert!(!bends_paint(&solid));

        let mut gradient = Paint::default();
        gradient.set_shader(skia::shaders::color(skia::Color::RED));
        assert!(bends_paint(&gradient));
    }

    /// Sums of red and blue over the inked pixels of `area`.
    fn red_and_blue_in(surface: &mut skia::Surface, area: skia::IRect) -> (u64, u64) {
        let image = surface.image_snapshot();
        let info = skia::ImageInfo::new(
            (SIZE, SIZE),
            skia::ColorType::RGBA8888,
            skia::AlphaType::Premul,
            None,
        );
        let mut pixels = vec![0u8; (SIZE * SIZE * 4) as usize];
        image.read_pixels(
            &info,
            &mut pixels,
            (SIZE * 4) as usize,
            (0, 0),
            skia::image::CachingHint::Allow,
        );
        let (mut red, mut blue) = (0, 0);
        for y in area.top..area.bottom {
            for x in area.left..area.right {
                let i = ((y * SIZE + x) * 4) as usize;
                red += pixels[i] as u64;
                blue += pixels[i + 2] as u64;
            }
        }
        (red, blue)
    }

    #[test]
    fn gradient_runs_along_the_curve() {
        let mut resources = RenderResources::try_new_headless().expect("headless resources");
        let _guard = TestRenderResourcesGuard::install(&mut resources);
        let gradient = Gradient::new(
            (0.0, 0.5),
            (1.0, 0.5),
            255,
            1.0,
            &[(skia::Color::RED, 0.0), (skia::Color::BLUE, 1.0)],
        );
        let selrect = Rect::from_xywh(20.0, 20.0, 200.0, 40.0);
        let mut content = TextContent::new(selrect, GrowType::Fixed);
        content.add_paragraph(text_with_fill(
            "hello world hello world",
            Fill::LinearGradient(gradient),
        ));
        let warp = TextWarp::new_path(vertical_line(), 0.0, false);
        content.set_warp(Some(warp.clone()));
        let mut shape = Shape::new(Uuid::nil());
        shape.set_shape_type(Type::Text(content.clone()));
        shape.set_selrect(20.0, 20.0, 220.0, 60.0);
        let mut builders = content.paragraph_builder_group_from_text(None);
        let mut layout = calculate_text_layout_data(&shape, &content, &mut builders, true);

        let mut surface = skia::surfaces::raster_n32_premul((SIZE, SIZE)).unwrap();
        paint(&mut surface, &mut layout, &warp);

        // On a vertical line the start of the text is at the top. A gradient
        // left in screen space would give every glyph the same color.
        let (top_red, top_blue) =
            red_and_blue_in(&mut surface, skia::IRect::from_ltrb(120, 20, 180, 60));
        let (low_red, low_blue) =
            red_and_blue_in(&mut surface, skia::IRect::from_ltrb(120, 150, 180, 220));
        assert!(top_red > top_blue, "top {top_red} {top_blue}");
        assert!(low_blue > low_red, "low {low_red} {low_blue}");
    }

    #[test]
    fn text_fills_a_circle_envelope() {
        let mut resources = RenderResources::try_new_headless().expect("headless resources");
        let _guard = TestRenderResourcesGuard::install(&mut resources);
        let circle = Path::from_skia_path_accurate(skia::Path::circle((150.0, 150.0), 100.0, None));
        let selrect = Rect::from_xywh(20.0, 20.0, 200.0, 40.0);
        let mut content = TextContent::new(selrect, GrowType::Fixed);
        content.add_paragraph(black_text("hello world"));
        let warp = TextWarp::new_envelope(circle).expect("envelope");
        content.set_warp(Some(warp.clone()));
        let mut shape = Shape::new(Uuid::nil());
        shape.set_shape_type(Type::Text(content.clone()));
        shape.set_selrect(20.0, 20.0, 220.0, 60.0);
        let mut builders = content.paragraph_builder_group_from_text(None);
        let mut layout = calculate_text_layout_data(&shape, &content, &mut builders, true);

        let mut surface = skia::surfaces::raster_n32_premul((SIZE, SIZE)).unwrap();
        paint(&mut surface, &mut layout, &warp);

        // Flat, the text is one 24px line. Filling the circle, its glyphs
        // reach well above and below that, and stay inside the circle.
        assert!(ink_in(
            &mut surface,
            skia::IRect::from_ltrb(0, 40, SIZE, 120)
        ));
        assert!(ink_in(
            &mut surface,
            skia::IRect::from_ltrb(0, 180, SIZE, 260)
        ));
        assert!(!ink_in(&mut surface, skia::IRect::from_ltrb(0, 0, 50, 50)));
        assert!(!ink_in(
            &mut surface,
            skia::IRect::from_ltrb(250, 250, SIZE, SIZE)
        ));
    }

    fn circle_envelope_text(text: &str) -> (TextLayoutData, TextWarp) {
        let circle = Path::from_skia_path_accurate(skia::Path::circle((150.0, 150.0), 100.0, None));
        let warp = TextWarp::new_envelope(circle).expect("envelope");
        (warped_layout(black_text(text), &warp), warp)
    }

    #[test]
    fn the_envelope_frame_holds_descenders() {
        let mut resources = RenderResources::try_new_headless().expect("headless resources");
        let _guard = TestRenderResourcesGuard::install(&mut resources);
        let (capitals, _) = circle_envelope_text("HHHH");
        let (descender, _) = circle_envelope_text("HHHHg");
        let capitals = capitals.warp_frame.unwrap().flat_box;
        let descender = descender.warp_frame.unwrap().flat_box;

        // Capitals run from the cap height down to the baseline.
        assert!(
            capitals.top < 0.0 && capitals.bottom.abs() < 0.5,
            "{capitals:?}"
        );
        assert!((descender.top - capitals.top).abs() < 0.5);
        assert!(descender.bottom > capitals.bottom + 1.0, "{descender:?}");
    }

    #[test]
    fn a_second_paint_reuses_the_bent_outlines() {
        let mut resources = RenderResources::try_new_headless().expect("headless resources");
        let _guard = TestRenderResourcesGuard::install(&mut resources);
        let (mut layout, warp) = circle_envelope_text("HH");
        let mut surface = skia::surfaces::raster_n32_premul((SIZE, SIZE)).unwrap();
        let mut bent = BentGlyphs::default();
        paint_kept(&mut surface, &mut layout, &warp, &mut bent);
        assert!(!bent.glyphs.is_empty());

        let marker = skia::Path::rect(skia::Rect::from_xywh(0.0, 0.0, 1.0, 1.0), None);
        bent.glyphs[0].path = Some(marker.clone());
        paint_kept(&mut surface, &mut layout, &warp, &mut bent);
        assert_eq!(
            bent.glyphs[0].path.as_ref().map(|path| *path.bounds()),
            Some(*marker.bounds())
        );
    }

    #[test]
    fn capitals_fill_a_circle_to_its_edges() {
        let mut resources = RenderResources::try_new_headless().expect("headless resources");
        let _guard = TestRenderResourcesGuard::install(&mut resources);
        let (mut layout, warp) = circle_envelope_text("HHHH");
        let mut surface = skia::surfaces::raster_n32_premul((SIZE, SIZE)).unwrap();
        paint(&mut surface, &mut layout, &warp);

        // The circle spans y 50..250 and x 50..250.
        assert!(ink_in(
            &mut surface,
            skia::IRect::from_ltrb(130, 50, 170, 56)
        ));
        assert!(ink_in(
            &mut surface,
            skia::IRect::from_ltrb(130, 244, 170, 250)
        ));
        assert!(ink_in(
            &mut surface,
            skia::IRect::from_ltrb(50, 140, 56, 160)
        ));
        assert!(ink_in(
            &mut surface,
            skia::IRect::from_ltrb(244, 140, 250, 160)
        ));
    }
}
