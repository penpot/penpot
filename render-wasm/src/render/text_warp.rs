//! Paints laid-out text through a [`TextWarp`].
//!
//! Each glyph run is drawn as one RSXform text blob with the paint of its
//! style run, so fills, strokes, masks and exports all follow the warp.
//! Decorations and list markers are bent as outlines.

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

pub fn paint_warped_layout(canvas: &Canvas, paragraphs: &mut [ParagraphLayout], warp: &TextWarp) {
    let Some(anchor) = warp_anchor(paragraphs) else {
        return;
    };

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
        let placed: Vec<_> = glyphs
            .iter()
            .zip(info.positions())
            .zip(advances)
            .filter_map(|((glyph, position), advance)| {
                let flat = run_origin + *position - anchor;
                warp.glyph_xform(flat.x, flat.y, advance)
                    .map(|xform| (*glyph, xform))
            })
            .collect();
        if placed.is_empty() {
            return;
        }

        let mut builder = TextBlobBuilder::new();
        let (run_glyphs, run_xforms) = builder.alloc_run_rsxform(font, placed.len());
        for (i, (glyph, xform)) in placed.into_iter().enumerate() {
            run_glyphs[i] = glyph;
            run_xforms[i] = xform;
        }
        if let Some(blob) = builder.make() {
            canvas.draw_text_blob(&blob, (0.0, 0.0), paint);
        }
    });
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
        calculate_text_layout_data, Fill, FontFamily, FontStyle, GrowType,
        Paragraph as TextParagraph, Path, Segment, Shape, SolidColor, TextAlign, TextContent,
        TextDirection, TextSpan, Type,
    };
    use crate::uuid::Uuid;

    const SIZE: i32 = 300;

    fn black_text(text: &str) -> TextParagraph {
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
            vec![Fill::Solid(SolidColor(skia::Color::BLACK))],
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
}
