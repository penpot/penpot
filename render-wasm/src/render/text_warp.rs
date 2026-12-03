//! Paints laid-out text through a [`TextWarp`].
//!
//! Each glyph run is drawn as one RSXform text blob with the paint of its
//! style run, so fills, strokes, masks and exports all follow the warp. A
//! paint with a shader is drawn glyph by glyph through a matrix instead, so
//! gradients and images bend with the glyphs. An envelope bends glyph
//! shapes, so its glyphs are drawn as bent outlines, or flat through one
//! matrix when it is a perspective.
//! Decorations and list markers are bent as outlines.

use std::borrow::Cow;

use skia_safe::{self as skia, textlayout::Paragraph, Canvas, Paint, TextBlobBuilder};

use crate::math::Point;
use crate::shapes::{ListMarker, ParagraphLayout, TextDecorationSegment, TextWarp};

/// Flat point the warp origin stands for: the text's left edge on the first
/// line's baseline.
pub fn warp_anchor(paragraphs: &[ParagraphLayout]) -> Option<Point> {
    let first = paragraphs.first()?;
    let baseline = first
        .paragraph
        .get_line_metrics()
        .first()
        .map(|line| line.baseline as f32)
        .unwrap_or_else(|| first.paragraph.alphabetic_baseline());
    Some(Point::new(first.x, first.y + baseline))
}

/// Box of the flat text block, in flat coordinates around `anchor`.
pub fn warp_flat_box(paragraphs: &[ParagraphLayout], anchor: Point) -> Option<skia::Rect> {
    let first = paragraphs.first()?;
    let last = paragraphs.last()?;
    let bottom = last.y + last.paragraph.height();
    Some(skia::Rect::from_xywh(
        first.x - anchor.x,
        first.y - anchor.y,
        first.paragraph.max_width(),
        bottom - first.y,
    ))
}

/// Ink bounds of the glyphs of `paragraphs` stacked from the top of the
/// first one, with no line spacing or unused line width around them.
pub fn ink_rect<'a>(paragraphs: impl Iterator<Item = &'a mut Paragraph>) -> Option<skia::Rect> {
    let mut result: Option<skia::Rect> = None;
    let mut top = 0.0;
    for paragraph in paragraphs {
        let height = paragraph.height();
        paragraph.visit(|_, info| {
            let Some(info) = info else {
                return;
            };
            let glyphs = info.glyphs();
            let mut bounds = vec![skia::Rect::default(); glyphs.len()];
            info.font().get_bounds(glyphs, &mut bounds, None);
            for (rect, position) in bounds.iter().zip(info.positions()) {
                if rect.is_empty() {
                    continue;
                }
                let origin = info.origin() + *position;
                let rect = rect.with_offset((origin.x, origin.y + top));
                match result.as_mut() {
                    Some(joined) => joined.join(rect),
                    None => result = Some(rect),
                }
            }
        });
        top += height;
    }
    result
}

/// Flat box a warp is framed with: the glyph `ink` (relative to the text
/// block at `block_origin`) when known, so an envelope is filled to its
/// edges, else the `layout_box`.
pub fn flat_box(
    layout_box: skia::Rect,
    ink: Option<skia::Rect>,
    block_origin: Point,
    anchor: Point,
) -> skia::Rect {
    match ink {
        Some(ink) => ink.with_offset((block_origin.x - anchor.x, block_origin.y - anchor.y)),
        None => layout_box,
    }
}

/// `warp` framed for the laid-out `paragraphs`, with their anchor.
pub fn framed_warp<'a>(
    paragraphs: &mut [ParagraphLayout],
    warp: &'a TextWarp,
) -> Option<(Cow<'a, TextWarp>, Point)> {
    let anchor = warp_anchor(paragraphs)?;
    let layout_box = warp_flat_box(paragraphs, anchor)?;
    let block_origin = Point::new(paragraphs[0].x, paragraphs[0].y);
    let ink = if warp.bends_glyphs() {
        ink_rect(paragraphs.iter_mut().map(|para| &mut para.paragraph))
    } else {
        None
    };
    Some((
        warp.framed(flat_box(layout_box, ink, block_origin, anchor)),
        anchor,
    ))
}

pub fn paint_warped_layout(canvas: &Canvas, paragraphs: &mut [ParagraphLayout], warp: &TextWarp) {
    let Some((warp, anchor)) = framed_warp(paragraphs, warp) else {
        return;
    };
    let warp = warp.as_ref();

    for para in paragraphs.iter_mut() {
        let origin = Point::new(para.x, para.y);
        paint_warped_paragraph(canvas, &mut para.paragraph, origin, anchor, warp);

        if let Some(marker) = &para.marker {
            draw_warped_marker(canvas, marker, anchor, warp);
        }

        for deco in &para.decorations {
            draw_warped_decoration(canvas, deco, anchor, warp);
        }
    }
}

/// Paint of each style run, keyed by its UTF-8 start.
fn style_paints(paragraph: &Paragraph) -> Vec<(usize, Paint)> {
    let mut paints: Vec<(usize, Paint)> = paragraph
        .get_line_metrics()
        .iter()
        .flat_map(|line| {
            line.get_style_metrics(line.start_index..line.end_index)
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

fn paint_warped_paragraph(
    canvas: &Canvas,
    paragraph: &mut Paragraph,
    origin: Point,
    anchor: Point,
    warp: &TextWarp,
) {
    let paints = style_paints(paragraph);

    paragraph.visit(|_, info| {
        let Some(info) = info else {
            return;
        };
        let start = info.utf8_starts().first().copied().unwrap_or(0) as usize;
        let Some(paint) = paint_at(&paints, start) else {
            return;
        };

        let font = info.font();
        let glyphs = info.glyphs();
        let mut advances = vec![0.0; glyphs.len()];
        font.get_widths(glyphs, &mut advances);

        let run_origin = origin + info.origin();

        if let Some(matrix) = warp.projective() {
            let flat: Vec<Point> = info
                .positions()
                .iter()
                .map(|position| run_origin + *position)
                .collect();
            draw_run_in_perspective(canvas, font, glyphs, &flat, &matrix, anchor, paint);
            return;
        }

        if warp.bends_glyphs() {
            for (glyph, position) in glyphs.iter().zip(info.positions()) {
                let flat = run_origin + *position - anchor;
                draw_bent_glyph(canvas, font, *glyph, flat, warp, paint);
            }
            return;
        }

        let placed: Vec<PlacedGlyph> = glyphs
            .iter()
            .zip(info.positions())
            .zip(advances)
            .filter_map(|((glyph, position), advance)| {
                let flat_origin = run_origin + *position;
                let flat = flat_origin - anchor;
                warp.glyph_xform(flat.x, flat.y, advance)
                    .map(|xform| PlacedGlyph {
                        glyph: *glyph,
                        flat_origin,
                        xform,
                    })
            })
            .collect();
        if placed.is_empty() {
            return;
        }

        if bends_paint(paint) {
            draw_glyphs_one_by_one(canvas, font, &placed, paint);
        } else {
            draw_glyph_run(canvas, font, &placed, paint);
        }
    });
}

struct PlacedGlyph {
    glyph: skia::GlyphId,
    /// Glyph origin in the flat layout.
    flat_origin: Point,
    xform: skia::RSXform,
}

/// A paint with a shader (gradient, image) must bend with the glyphs: it is
/// read in the flat layout and each glyph is moved onto the curve. A plain
/// color looks the same either way and takes the faster single blob.
fn bends_paint(paint: &Paint) -> bool {
    paint.shader().is_some()
}

/// Matrix that moves the flat glyph at `flat_origin` to where `xform` puts
/// it on the curve.
fn glyph_matrix(xform: &skia::RSXform, flat_origin: Point) -> skia::Matrix {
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
        let mut builder = TextBlobBuilder::new();
        builder.alloc_run(font, 1, placed.flat_origin, None)[0] = placed.glyph;
        let Some(blob) = builder.make() else {
            continue;
        };
        canvas.save();
        canvas.concat(&glyph_matrix(&placed.xform, placed.flat_origin));
        canvas.draw_text_blob(&blob, (0.0, 0.0), paint);
        canvas.restore();
    }
}

/// Draws a run flat through a perspective `matrix` (from flat coordinates
/// around `anchor`), so fills, images and gradients follow it.
fn draw_run_in_perspective(
    canvas: &Canvas,
    font: &skia::Font,
    glyphs: &[skia::GlyphId],
    positions: &[Point],
    matrix: &skia::Matrix,
    anchor: Point,
    paint: &Paint,
) {
    let mut builder = TextBlobBuilder::new();
    let (run_glyphs, run_positions) = builder.alloc_run_pos(font, glyphs.len(), None);
    run_glyphs.copy_from_slice(glyphs);
    run_positions.copy_from_slice(positions);
    let Some(blob) = builder.make() else {
        return;
    };
    let mut to_canvas = *matrix;
    to_canvas.pre_translate((-anchor.x, -anchor.y));
    canvas.save();
    canvas.concat(&to_canvas);
    canvas.draw_text_blob(&blob, (0.0, 0.0), paint);
    canvas.restore();
}

/// Draws the outline of `glyph`, whose origin is at `flat`, bent through
/// the warp. Glyphs with no outline (color emoji) are skipped.
fn draw_bent_glyph(
    canvas: &Canvas,
    font: &skia::Font,
    glyph: skia::GlyphId,
    flat: Point,
    warp: &TextWarp,
    paint: &Paint,
) {
    let Some(outline) = font.get_path(glyph) else {
        return;
    };
    let mut paint = paint.clone();
    paint.set_anti_alias(true);
    canvas.draw_path(
        &warp.warp_path(&outline.with_offset((flat.x, flat.y))),
        &paint,
    );
}

/// Bends `flat` (in layout coordinates) through the warp.
fn warp_outline(flat: &skia::Path, anchor: Point, warp: &TextWarp) -> skia::Path {
    warp.warp_path(&flat.with_offset((-anchor.x, -anchor.y)))
}

fn draw_warped_decoration(
    canvas: &Canvas,
    deco: &TextDecorationSegment,
    anchor: Point,
    warp: &TextWarp,
) {
    let mut paint = deco.text_style.foreground();
    paint.set_anti_alias(true);
    let bar = skia::Path::rect(deco.rect(), None);
    canvas.draw_path(&warp_outline(&bar, anchor, warp), &paint);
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
        TextDirection, TextSpan, Type,
    };
    use crate::uuid::Uuid;

    const SIZE: i32 = 300;

    fn black_text(text: &str) -> TextParagraph {
        text_with_fill(text, Fill::Solid(SolidColor(skia::Color::BLACK)))
    }

    fn text_with_fill(text: &str, fill: Fill) -> TextParagraph {
        let span = TextSpan::new(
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
        );
        TextParagraph::new(
            TextAlign::Left,
            TextDirection::LTR,
            None,
            None,
            1.2,
            0.0,
            vec![span],
        )
    }

    /// A 200x40 text at (20, 20) laid on `curve`.
    fn layout_on(curve: Option<Path>) -> (Vec<ParagraphLayout>, Option<TextWarp>) {
        let selrect = Rect::from_xywh(20.0, 20.0, 200.0, 40.0);
        let mut content = TextContent::new(selrect, GrowType::Fixed);
        content.add_paragraph(black_text("hello world"));
        let warp = curve.map(|curve| TextWarp::new_path(curve, 0.0, false));
        content.set_warp(warp.clone());
        let mut shape = Shape::new(Uuid::nil());
        shape.set_shape_type(Type::Text(content.clone()));
        shape.set_selrect(20.0, 20.0, 220.0, 60.0);
        let mut builders = content.paragraph_builder_group_from_text(None);
        let layout = calculate_text_layout_data(&shape, &content, &mut builders, true);
        (layout.paragraphs, warp)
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
        let (paragraphs, _) = layout_on(None);
        let first = &paragraphs[0];
        let baseline = first.paragraph.get_line_metrics()[0].baseline as f32;
        assert_eq!(
            warp_anchor(&paragraphs),
            Some(Point::new(first.x, first.y + baseline))
        );
    }

    #[test]
    fn text_on_a_vertical_line_paints_along_it() {
        let mut resources = RenderResources::try_new_headless().expect("headless resources");
        let _guard = TestRenderResourcesGuard::install(&mut resources);
        let (mut paragraphs, warp) = layout_on(Some(vertical_line()));
        let mut surface = skia::surfaces::raster_n32_premul((SIZE, SIZE)).unwrap();
        paint_warped_layout(surface.canvas(), &mut paragraphs, warp.as_ref().unwrap());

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
        let (mut paragraphs, warp) = layout_on(Some(short));
        let mut surface = skia::surfaces::raster_n32_premul((SIZE, SIZE)).unwrap();
        paint_warped_layout(surface.canvas(), &mut paragraphs, warp.as_ref().unwrap());

        assert!(ink_in(
            &mut surface,
            skia::IRect::from_ltrb(130, 15, 170, 65)
        ));
        assert!(!ink_in(
            &mut surface,
            skia::IRect::from_ltrb(0, 80, SIZE, SIZE)
        ));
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
        for data in &position_data {
            assert!(data.x > 120.0 && data.x + data.width < 180.0, "{data:?}");
            assert!(data.height > data.width, "{data:?}");
        }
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
        let mut paragraphs =
            calculate_text_layout_data(&shape, &content, &mut builders, true).paragraphs;

        let mut surface = skia::surfaces::raster_n32_premul((SIZE, SIZE)).unwrap();
        paint_warped_layout(surface.canvas(), &mut paragraphs, &warp);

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
        let mut paragraphs =
            calculate_text_layout_data(&shape, &content, &mut builders, true).paragraphs;

        let mut surface = skia::surfaces::raster_n32_premul((SIZE, SIZE)).unwrap();
        paint_warped_layout(surface.canvas(), &mut paragraphs, &warp);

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

    fn circle_envelope_text(text: &str) -> (Vec<ParagraphLayout>, TextWarp) {
        let circle = Path::from_skia_path_accurate(skia::Path::circle((150.0, 150.0), 100.0, None));
        let selrect = Rect::from_xywh(20.0, 20.0, 200.0, 40.0);
        let mut content = TextContent::new(selrect, GrowType::Fixed);
        content.add_paragraph(black_text(text));
        let warp = TextWarp::new_envelope(circle).expect("envelope");
        content.set_warp(Some(warp.clone()));
        let mut shape = Shape::new(Uuid::nil());
        shape.set_shape_type(Type::Text(content.clone()));
        shape.set_selrect(20.0, 20.0, 220.0, 60.0);
        let mut builders = content.paragraph_builder_group_from_text(None);
        let layout = calculate_text_layout_data(&shape, &content, &mut builders, true);
        (layout.paragraphs, warp)
    }

    #[test]
    fn ink_is_tighter_than_the_line_box() {
        let mut resources = RenderResources::try_new_headless().expect("headless resources");
        let _guard = TestRenderResourcesGuard::install(&mut resources);
        let (mut paragraphs, _) = circle_envelope_text("HH");
        let line_height = paragraphs[0].paragraph.height();
        let line_width = paragraphs[0].paragraph.max_width();

        let ink = ink_rect(paragraphs.iter_mut().map(|para| &mut para.paragraph)).unwrap();
        assert!(ink.top > 0.0 && ink.bottom < line_height, "{ink:?}");
        assert!(ink.width() < line_width * 0.5, "{ink:?}");
    }

    #[test]
    fn capitals_fill_a_circle_to_its_edges() {
        let mut resources = RenderResources::try_new_headless().expect("headless resources");
        let _guard = TestRenderResourcesGuard::install(&mut resources);
        let (mut paragraphs, warp) = circle_envelope_text("HHHH");
        let mut surface = skia::surfaces::raster_n32_premul((SIZE, SIZE)).unwrap();
        paint_warped_layout(surface.canvas(), &mut paragraphs, &warp);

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
