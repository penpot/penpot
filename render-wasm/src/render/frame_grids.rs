//! Board grids (square, column and row layout guides), drawn into the tiles.
//!
//! The grids live on the board (`Frame::grids`) as parameters. The renderer
//! draws them when it leaves a board, over the board's children and strokes,
//! so they are cached in the tiles like the rest of the board: panning costs
//! nothing, and a tile only builds the part of a grid that falls inside it,
//! batched into one path per grid.

use std::ops::Range;

use skia_safe::{self as skia};

use crate::math::{is_close_to, Rect};
use crate::shapes::{FrameGrid, FrameGridAlign, FrameGridKind, Shape};

/// Number of tracks a column/row grid gets when neither its count nor its
/// track length is set.
const DEFAULT_TRACKS: f32 = 12.0;

/// Resolved tracks (the columns or the rows) of a column/row grid along one
/// axis.
#[derive(Debug, Clone, Copy, PartialEq)]
struct Tracks {
    /// Position of the start of the first track.
    first: f32,
    length: f32,
    gutter: f32,
    count: u32,
}

impl Tracks {
    /// Distance between the starts of two consecutive tracks.
    fn step(&self) -> f32 {
        self.length + self.gutter
    }

    fn start(&self, index: u32) -> f32 {
        self.first + self.step() * index as f32
    }

    /// A gutter close to zero counts as none: the tracks are then drawn as
    /// lines instead of filled areas.
    fn has_gutter(&self) -> bool {
        !is_close_to(self.gutter, 0.0)
    }

    /// Indices of the tracks that overlap the span `[lo, hi]`.
    fn visible(&self, lo: f32, hi: f32) -> Range<u32> {
        let step = self.step();
        if step.is_nan() || step <= 0.0 {
            return 0..0;
        }
        let indices = indices(self.first, step, lo - self.length, hi);
        indices.start..indices.end.min(self.count)
    }
}

/// Indices `i >= 0` for which `first + step * i` lies inside `[lo, hi]`.
/// `step` must be positive.
fn indices(first: f32, step: f32, lo: f32, hi: f32) -> Range<u32> {
    let last = ((hi - first) / step).floor();
    if last < 0.0 {
        return 0..0;
    }
    let start = ((lo - first) / step).ceil().max(0.0) as u32;
    start..(last as u32).saturating_add(1)
}

/// Resolves the tracks of a column grid (`origin` and `total` are the board's
/// left and width) or of a row grid (its top and height).
///
/// Returns `None` when the grid has no track to draw.
fn resolve_tracks(origin: f32, total: f32, grid: &FrameGrid) -> Option<Tracks> {
    let margin = grid.margin;
    let gutter = grid.gutter;

    let count = match grid.size {
        Some(size) => size,
        None => {
            let space = total - (margin + (margin - gutter));
            let length = grid
                .item_length
                .unwrap_or((space - gutter * DEFAULT_TRACKS) / DEFAULT_TRACKS);
            (space / (length + gutter)).floor()
        }
    };

    if !count.is_finite() || count < 1.0 {
        return None;
    }

    let length = grid
        .item_length
        .unwrap_or(total / count - gutter + gutter / count - margin * 2.0 / count);

    let gaps = count - 1.0;
    let offset = match grid.align {
        FrameGridAlign::End => total - length * count - gutter * gaps - margin,
        FrameGridAlign::Center => (total - length * count - gutter * gaps) / 2.0,
        FrameGridAlign::Start | FrameGridAlign::Stretch => margin,
    };

    let gutter = if grid.align == FrameGridAlign::Stretch {
        let stretched = (total - length * count - margin * 2.0) / gaps;
        if stretched.is_nan() || stretched == f32::INFINITY {
            0.0
        } else {
            gutter.max(0.0).max(stretched)
        }
    } else {
        gutter
    };

    if !length.is_finite() || !gutter.is_finite() || !offset.is_finite() {
        return None;
    }

    Some(Tracks {
        first: origin + offset,
        length,
        gutter,
        count: count.ceil() as u32,
    })
}

/// Draws the lines of a square grid whose cells start at the top left corner
/// of `frame`. Only the lines inside `clip` are generated.
///
/// The SVG renderer draws each line on the edge of a pattern tile, which
/// clips away half of it: what shows is half a line wide, just right of (or
/// below) the grid position. The lines here look the same.
fn render_square(
    canvas: &skia::Canvas,
    frame: Rect,
    clip: Rect,
    grid: &FrameGrid,
    stroke_width: f32,
) {
    let Some(size) = grid.size else {
        return;
    };
    if size.is_nan() || size <= 0.0 {
        return;
    }

    let width = stroke_width / 2.0;
    let shift = width / 2.0;

    let mut pb = skia::PathBuilder::new();
    for i in indices(frame.left, size, clip.left, clip.right) {
        let x = frame.left + size * i as f32 + shift;
        pb.move_to((x, clip.top));
        pb.line_to((x, clip.bottom));
    }
    for i in indices(frame.top, size, clip.top, clip.bottom) {
        let y = frame.top + size * i as f32 + shift;
        pb.move_to((clip.left, y));
        pb.line_to((clip.right, y));
    }

    let mut paint = skia::Paint::default();
    paint
        .set_style(skia::PaintStyle::Stroke)
        .set_color(grid.color)
        .set_stroke_width(width)
        .set_anti_alias(true);
    canvas.draw_path(&pb.detach(), &paint);
}

/// Draws a column or row grid: filled tracks when there is a gutter between
/// them, otherwise the lines that delimit them. Only the tracks inside `clip`
/// are generated.
fn render_tracks(
    canvas: &skia::Canvas,
    frame: Rect,
    clip: Rect,
    grid: &FrameGrid,
    stroke_width: f32,
) {
    let columns = grid.kind == FrameGridKind::Column;
    let (origin, total, lo, hi) = if columns {
        (frame.left, frame.width(), clip.left, clip.right)
    } else {
        (frame.top, frame.height(), clip.top, clip.bottom)
    };

    let Some(tracks) = resolve_tracks(origin, total, grid) else {
        return;
    };
    let visible = tracks.visible(lo, hi);
    if visible.is_empty() {
        return;
    }

    let mut pb = skia::PathBuilder::new();
    if tracks.has_gutter() {
        for i in visible {
            let start = tracks.start(i);
            let rect = if columns {
                Rect::from_xywh(start, clip.top, tracks.length, clip.height())
            } else {
                Rect::from_xywh(clip.left, start, clip.width(), tracks.length)
            };
            pb.add_rect(rect, None, None);
        }
        let mut paint = skia::Paint::default();
        paint
            .set_style(skia::PaintStyle::Fill)
            .set_color(grid.color)
            .set_anti_alias(true);
        canvas.draw_path(&pb.detach(), &paint);
        return;
    }

    let mut line = |at: f32| {
        if columns {
            pb.move_to((at, clip.top));
            pb.line_to((at, clip.bottom));
        } else {
            pb.move_to((clip.left, at));
            pb.line_to((clip.right, at));
        }
    };
    for i in visible {
        if i == 0 {
            line(tracks.start(0));
        }
        line(tracks.start(i) + tracks.length);
    }
    let mut paint = skia::Paint::default();
    paint
        .set_style(skia::PaintStyle::Stroke)
        .set_color(grid.color)
        .set_stroke_width(stroke_width)
        .set_anti_alias(true);
    canvas.draw_path(&pb.detach(), &paint);
}

/// Draws the grids of `frame` on `canvas`, which maps document units to
/// device pixels at `scale`. Only the part inside `area` (document units, the
/// tile being drawn) is generated, and the drawing is clipped to the board.
///
/// Lines are one CSS pixel (`dpr` device pixels) wide. The caller skips
/// rotated boards.
pub fn render(canvas: &skia::Canvas, frame: &Shape, area: Rect, scale: f32, dpr: f32) {
    let rect = frame.selrect();
    let stroke_width = dpr / scale;
    // A line just outside `area` still reaches into it by half its width.
    let mut clip = rect;
    if !clip.intersect(area.with_outset((stroke_width, stroke_width))) {
        return;
    }

    canvas.save();
    canvas.clip_rect(rect, None, true);
    for grid in frame.frame_grids() {
        match grid.kind {
            FrameGridKind::Square => render_square(canvas, rect, clip, grid, stroke_width),
            FrameGridKind::Column | FrameGridKind::Row => {
                render_tracks(canvas, rect, clip, grid, stroke_width)
            }
        }
    }
    canvas.restore();
}
