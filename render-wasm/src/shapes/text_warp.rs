//! Maps flat text layout onto another shape.
//!
//! Flat coordinates are relative to the text start: `x` is the distance
//! along the laid-out line from the text origin and `y` the offset from the
//! first line's baseline (positive down). Renderers, bounds and the text
//! editor only use the methods of [`TextWarp`], so they do not depend on the
//! kind of warp.
//!
//! A [`TextWarp::Path`] moves each glyph rigidly along a curve. A
//! [`TextWarp::Envelope`] stretches the whole flat text block into the area
//! between a top and a bottom edge, so glyph shapes bend too. An envelope
//! needs the flat block box: renderers get it through [`TextWarp::framed`].

use std::borrow::Cow;

use skia_safe::{self as skia, ContourMeasure, ContourMeasureIter, Matrix, Point, RSXform, Vector};

use super::{Path, Segment};

/// Longest flat distance between two samples when bending an outline.
const MAX_SAMPLE_STEP: f32 = 2.0;
const MAX_SAMPLES_PER_SEGMENT: usize = 64;
/// Samples used to find the nearest curve point before refining it.
const MIN_INVERT_SAMPLES: usize = 64;
const INVERT_REFINE_STEPS: usize = 24;

#[derive(Debug, Clone)]
pub enum TextWarp {
    Path(PathWarp),
    Envelope(EnvelopeWarp),
}

impl TextWarp {
    pub fn new_path(curve: Path, start_offset: f32, flip: bool) -> Self {
        Self::Path(PathWarp::new(curve, start_offset, flip))
    }

    /// Envelope between the edges of `curve`: two open contours are the top
    /// and bottom edges, one closed contour is split at its left and right
    /// ends. `None` when `curve` gives no edges.
    pub fn new_envelope(curve: Path) -> Option<Self> {
        EnvelopeWarp::new(curve).map(Self::Envelope)
    }

    /// The warp for a text whose flat block is `flat_box` (flat
    /// coordinates). Only an envelope depends on it.
    pub fn framed(&self, flat_box: skia::Rect) -> Cow<'_, Self> {
        match self {
            Self::Path(_) => Cow::Borrowed(self),
            Self::Envelope(warp) => Cow::Owned(Self::Envelope(warp.framed(flat_box))),
        }
    }

    /// Whether glyph shapes bend, so glyphs must be drawn as bent outlines
    /// instead of being moved whole.
    pub fn bends_glyphs(&self) -> bool {
        matches!(self, Self::Envelope(_))
    }

    /// Perspective matrix from flat coordinates when the warp is one. Set
    /// for a framed envelope with two straight edges.
    pub fn projective(&self) -> Option<Matrix> {
        match self {
            Self::Path(_) => None,
            Self::Envelope(warp) => warp.perspective,
        }
    }

    /// Width the flat text is laid out with.
    pub fn layout_width(&self) -> Option<f32> {
        match self {
            Self::Path(warp) => warp.layout_width(),
            Self::Envelope(_) => None,
        }
    }

    pub fn map_point(&self, flat: Point) -> Point {
        match self {
            Self::Path(warp) => warp.map_point(flat),
            Self::Envelope(warp) => warp.map_point(flat),
        }
    }

    pub fn invert_point(&self, point: Point) -> Option<Point> {
        match self {
            Self::Path(warp) => warp.invert_point(point),
            Self::Envelope(warp) => warp.invert_point(point),
        }
    }

    /// Transform for a glyph whose left edge is at `left` on a line whose
    /// baseline is `baseline` (flat coordinates). `None` hides the glyph,
    /// and always for an envelope, which bends glyph shapes.
    pub fn glyph_xform(&self, left: f32, baseline: f32, advance: f32) -> Option<RSXform> {
        match self {
            Self::Path(warp) => warp.glyph_xform(left, baseline, advance),
            Self::Envelope(_) => None,
        }
    }

    pub fn warp_path(&self, flat: &skia::Path) -> skia::Path {
        let flat = Path::from_skia_path(flat.clone());
        let mut builder = skia::PathBuilder::new();
        let mut last = Point::default();
        let mut start = Point::default();

        for segment in flat.segments() {
            match *segment {
                Segment::MoveTo((x, y)) => {
                    last = Point::new(x, y);
                    start = last;
                    builder.move_to(self.map_point(last));
                }
                Segment::LineTo((x, y)) => {
                    let end = Point::new(x, y);
                    self.add_sampled(&mut builder, last, end, |t| lerp(last, end, t));
                    last = end;
                }
                Segment::CurveTo((c1, c2, (x, y))) => {
                    let c1 = Point::new(c1.0, c1.1);
                    let c2 = Point::new(c2.0, c2.1);
                    let end = Point::new(x, y);
                    let from = last;
                    self.add_sampled(&mut builder, from, end, |t| {
                        cubic_point(from, c1, c2, end, t)
                    });
                    last = end;
                }
                Segment::Close => {
                    if last != start {
                        let from = last;
                        self.add_sampled(&mut builder, from, start, |t| lerp(from, start, t));
                    }
                    builder.close();
                    last = start;
                }
            }
        }

        let mut path = builder.detach();
        path.set_fill_type(flat.to_skia_path(None).fill_type());
        path
    }

    /// Bounds of the flat `rect` once bent. `anchor` is the flat point the
    /// warp origin stands for.
    pub fn bend_rect(&self, rect: skia::Rect, anchor: Point) -> skia::Rect {
        let flat = skia::Path::rect(rect.with_offset((-anchor.x, -anchor.y)), None);
        *self.warp_path(&flat).bounds()
    }

    fn add_sampled(
        &self,
        builder: &mut skia::PathBuilder,
        from: Point,
        to: Point,
        point_at: impl Fn(f32) -> Point,
    ) {
        let chord = (to - from).length();
        let samples = ((chord / MAX_SAMPLE_STEP).ceil() as usize).clamp(1, MAX_SAMPLES_PER_SEGMENT);
        for i in 1..=samples {
            let t = i as f32 / samples as f32;
            builder.line_to(self.map_point(point_at(t)));
        }
    }

    pub fn transform(&mut self, transform: &Matrix) {
        match self {
            Self::Path(warp) => warp.transform(transform),
            Self::Envelope(warp) => warp.transform(transform),
        }
    }
}

/// Text that follows the first contour of a curve.
#[derive(Clone)]
pub struct PathWarp {
    curve: Path,
    start_offset: f32,
    flip: bool,
    contour: Option<ContourMeasure>,
}

impl std::fmt::Debug for PathWarp {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("PathWarp")
            .field("curve", &self.curve)
            .field("start_offset", &self.start_offset)
            .field("flip", &self.flip)
            .finish()
    }
}

impl PathWarp {
    fn new(curve: Path, start_offset: f32, flip: bool) -> Self {
        let contour = Self::first_contour(&curve);
        Self {
            curve,
            start_offset: start_offset.clamp(0.0, 1.0),
            flip,
            contour,
        }
    }

    fn first_contour(curve: &Path) -> Option<ContourMeasure> {
        ContourMeasureIter::new(&curve.to_skia_path(None), false, None).next()
    }

    fn transform(&mut self, transform: &Matrix) {
        self.curve.transform(transform);
        self.contour = Self::first_contour(&self.curve);
    }

    fn layout_width(&self) -> Option<f32> {
        self.contour.as_ref().map(|contour| contour.length())
    }

    /// Contour distance for a flat `x`. `None` when it is past an open end.
    fn contour_distance(&self, contour: &ContourMeasure, x: f32) -> Option<f32> {
        let length = contour.length();
        let mut distance = self.start_offset * length + x;
        if contour.is_closed() {
            distance = distance.rem_euclid(length);
        } else if !(0.0..=length).contains(&distance) {
            return None;
        }
        Some(if self.flip {
            length - distance
        } else {
            distance
        })
    }

    /// Point and unit tangent in text direction at a flat `x`. Past an open
    /// end the curve continues straight along its end tangent.
    fn frame_at(&self, contour: &ContourMeasure, x: f32) -> Option<(Point, Vector)> {
        if let Some(distance) = self.contour_distance(contour, x) {
            let (point, tangent) = contour.pos_tan(distance)?;
            return Some((point, self.oriented(tangent)));
        }

        let length = contour.length();
        let distance = self.start_offset * length + x;
        let past_end = distance > length;
        let edge = if past_end != self.flip { length } else { 0.0 };
        let (point, tangent) = contour.pos_tan(edge)?;
        let tangent = self.oriented(tangent);
        let overflow = if past_end {
            distance - length
        } else {
            distance
        };
        Some((point + tangent * overflow, tangent))
    }

    fn oriented(&self, tangent: Vector) -> Vector {
        if self.flip {
            -tangent
        } else {
            tangent
        }
    }

    fn map_point(&self, flat: Point) -> Point {
        let Some(contour) = &self.contour else {
            return flat;
        };
        let Some((point, tangent)) = self.frame_at(contour, flat.x) else {
            return flat;
        };
        point + normal(tangent) * flat.y
    }

    fn glyph_xform(&self, left: f32, baseline: f32, advance: f32) -> Option<RSXform> {
        let contour = self.contour.as_ref()?;
        let half = advance * 0.5;
        let distance = self.contour_distance(contour, left + half)?;
        let (center, tangent) = contour.pos_tan(distance)?;
        let tangent = self.oriented(tangent);
        let origin = center - tangent * half + normal(tangent) * baseline;
        Some(RSXform::new(tangent.x, tangent.y, origin))
    }

    fn invert_point(&self, point: Point) -> Option<Point> {
        let contour = self.contour.as_ref()?;
        let length = contour.length();
        let samples = MIN_INVERT_SAMPLES.max((length / MAX_SAMPLE_STEP) as usize);
        let step = length / samples as f32;
        let squared_distance = |d: f32| {
            contour
                .pos_tan(d)
                .map(|(p, _)| (p - point).length() * (p - point).length())
                .unwrap_or(f32::MAX)
        };

        let mut best = 0.0;
        let mut best_squared = f32::MAX;
        for i in 0..=samples {
            let d = i as f32 * step;
            let squared = squared_distance(d);
            if squared < best_squared {
                best = d;
                best_squared = squared;
            }
        }

        let mut low = (best - step).max(0.0);
        let mut high = (best + step).min(length);
        for _ in 0..INVERT_REFINE_STEPS {
            let a = low + (high - low) / 3.0;
            let b = high - (high - low) / 3.0;
            if squared_distance(a) < squared_distance(b) {
                high = b;
            } else {
                low = a;
            }
        }
        let distance = (low + high) * 0.5;

        let (on_curve, tangent) = contour.pos_tan(distance)?;
        let tangent = self.oriented(tangent);
        let along = if self.flip {
            length - distance
        } else {
            distance
        };
        let mut x = along - self.start_offset * length;
        if contour.is_closed() {
            x = x.rem_euclid(length);
        }
        let y = (point - on_curve).dot(normal(tangent));
        Some(Point::new(x, y))
    }
}

/// Distance between samples taken along a closed outline to find its left
/// and right ends, and the bounds on their number.
const SPLIT_SAMPLE_STEP: f32 = 0.25;
const MIN_SPLIT_SAMPLES: usize = 256;
const MAX_SPLIT_SAMPLES: usize = 8192;
/// Outline points this close to the left or right end (as a share of the
/// outline width) count as that end, so a flat side splits at its corners.
const SPLIT_END_SHARE: f32 = 0.005;
/// An edge is straight when its length is this close to its chord.
const STRAIGHT_TOLERANCE: f32 = 0.001;

/// One edge of an envelope, walked from left to right.
#[derive(Clone)]
struct Edge {
    contour: ContourMeasure,
    reversed: bool,
    straight: bool,
}

impl Edge {
    fn new(contour: ContourMeasure) -> Option<Self> {
        let length = contour.length();
        let (start, _) = contour.pos_tan(0.0)?;
        let (end, _) = contour.pos_tan(length)?;
        let chord = (end - start).length();
        Some(Self {
            reversed: end.x < start.x,
            straight: length - chord <= length * STRAIGHT_TOLERANCE,
            contour,
        })
    }

    fn from_path(path: &skia::Path) -> Option<Self> {
        Self::new(ContourMeasureIter::new(path, false, None).next()?)
    }

    /// Point at share `u` (clamped to 0..1) of the edge, from the left.
    fn at(&self, u: f32) -> Point {
        let length = self.contour.length();
        let along = u.clamp(0.0, 1.0) * length;
        let distance = if self.reversed { length - along } else { along };
        self.contour
            .pos_tan(distance)
            .map(|(point, _)| point)
            .unwrap_or_default()
    }
}

/// Text block stretched between a top and a bottom edge.
#[derive(Clone)]
pub struct EnvelopeWarp {
    curve: Path,
    top: Edge,
    bottom: Edge,
    flat_box: skia::Rect,
    perspective: Option<Matrix>,
}

impl std::fmt::Debug for EnvelopeWarp {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("EnvelopeWarp")
            .field("curve", &self.curve)
            .field("flat_box", &self.flat_box)
            .field("perspective", &self.perspective)
            .finish()
    }
}

impl EnvelopeWarp {
    fn new(curve: Path) -> Option<Self> {
        let (top, bottom) = Self::edges(&curve)?;
        Some(Self {
            curve,
            top,
            bottom,
            flat_box: skia::Rect::new_empty(),
            perspective: None,
        })
    }

    fn edges(curve: &Path) -> Option<(Edge, Edge)> {
        let path = curve.to_skia_path(None);
        let contours: Vec<ContourMeasure> = ContourMeasureIter::new(&path, false, None).collect();
        let (a, b) = match contours.as_slice() {
            [] => return None,
            [outline] if outline.is_closed() => split_outline(outline)?,
            [_] => return None,
            [first, second, ..] => (Edge::new(first.clone())?, Edge::new(second.clone())?),
        };
        Some(if a.at(0.5).y <= b.at(0.5).y {
            (a, b)
        } else {
            (b, a)
        })
    }

    fn framed(&self, flat_box: skia::Rect) -> Self {
        let perspective = if self.top.straight && self.bottom.straight {
            let src = [
                Point::new(flat_box.left, flat_box.top),
                Point::new(flat_box.right, flat_box.top),
                Point::new(flat_box.right, flat_box.bottom),
                Point::new(flat_box.left, flat_box.bottom),
            ];
            let dst = [
                self.top.at(0.0),
                self.top.at(1.0),
                self.bottom.at(1.0),
                self.bottom.at(0.0),
            ];
            Matrix::from_poly_to_poly(&src, &dst)
        } else {
            None
        };
        Self {
            flat_box,
            perspective,
            ..self.clone()
        }
    }

    fn transform(&mut self, transform: &Matrix) {
        let mut curve = self.curve.clone();
        curve.transform(transform);
        if let Some(warp) = Self::new(curve) {
            *self = warp.framed(self.flat_box);
        }
    }

    /// Share of the flat box width and height of `flat`.
    fn shares(&self, flat: Point) -> Option<(f32, f32)> {
        let flat_box = self.flat_box;
        (flat_box.width() > 0.0 && flat_box.height() > 0.0).then(|| {
            (
                (flat.x - flat_box.left) / flat_box.width(),
                (flat.y - flat_box.top) / flat_box.height(),
            )
        })
    }

    fn map_point(&self, flat: Point) -> Point {
        if let Some(matrix) = &self.perspective {
            return matrix.map_point(flat);
        }
        let Some((u, v)) = self.shares(flat) else {
            return flat;
        };
        lerp(self.top.at(u), self.bottom.at(u), v)
    }

    fn invert_point(&self, point: Point) -> Option<Point> {
        if let Some(matrix) = &self.perspective {
            return matrix.invert().map(|inverse| inverse.map_point(point));
        }
        self.shares(Point::default())?;

        let distance = |u: f32| distance_to_segment(point, self.top.at(u), self.bottom.at(u));
        let samples = MIN_INVERT_SAMPLES * 2;
        let step = 1.0 / samples as f32;
        let mut best = 0.0;
        let mut best_distance = f32::MAX;
        for i in 0..=samples {
            let u = i as f32 * step;
            let d = distance(u);
            if d < best_distance {
                best = u;
                best_distance = d;
            }
        }

        let mut low = (best - step).max(0.0);
        let mut high = (best + step).min(1.0);
        for _ in 0..INVERT_REFINE_STEPS {
            let a = low + (high - low) / 3.0;
            let b = high - (high - low) / 3.0;
            if distance(a) < distance(b) {
                high = b;
            } else {
                low = a;
            }
        }
        let u = (low + high) * 0.5;

        let top = self.top.at(u);
        let axis = self.bottom.at(u) - top;
        let squared = axis.dot(axis);
        let v = if squared > 0.0 {
            (point - top).dot(axis) / squared
        } else {
            0.0
        };
        let flat_box = self.flat_box;
        Some(Point::new(
            flat_box.left + u * flat_box.width(),
            flat_box.top + v * flat_box.height(),
        ))
    }
}

/// Splits a closed outline into its top and bottom edges, both running from
/// its left end to its right end. A flat left or right side belongs to
/// neither edge: the top takes its upper corner, the bottom its lower one.
fn split_outline(outline: &ContourMeasure) -> Option<(Edge, Edge)> {
    let length = outline.length();
    let count = ((length / SPLIT_SAMPLE_STEP) as usize).clamp(MIN_SPLIT_SAMPLES, MAX_SPLIT_SAMPLES);
    let samples: Vec<(f32, Point)> = (0..count)
        .filter_map(|i| {
            let distance = length * i as f32 / count as f32;
            outline
                .pos_tan(distance)
                .map(|(point, _)| (distance, point))
        })
        .collect();
    let min_x = samples.iter().map(|(_, p)| p.x).fold(f32::MAX, f32::min);
    let max_x = samples.iter().map(|(_, p)| p.x).fold(f32::MIN, f32::max);
    let tolerance = ((max_x - min_x) * SPLIT_END_SHARE).max(0.01);

    let end = |x: f32, upper: bool| {
        samples
            .iter()
            .filter(|(_, p)| (p.x - x).abs() <= tolerance)
            .min_by(|(_, a), (_, b)| {
                let (a, b) = if upper { (a.y, b.y) } else { (b.y, a.y) };
                a.total_cmp(&b)
            })
            .map(|(distance, _)| *distance)
    };

    let top = outline_part(outline, end(min_x, true)?, end(max_x, true)?, true)?;
    let bottom = outline_part(outline, end(min_x, false)?, end(max_x, false)?, false)?;
    Some((top, bottom))
}

/// The part of `outline` between `a` and `b` (distances) that runs above
/// (`upper`) or below the other part.
fn outline_part(outline: &ContourMeasure, a: f32, b: f32, upper: bool) -> Option<Edge> {
    let forward = Edge::from_path(&outline_segment(outline, a, b)?);
    let backward = Edge::from_path(&outline_segment(outline, b, a)?);
    match (forward, backward) {
        (Some(forward), Some(backward)) => {
            let forward_is_upper = forward.at(0.5).y <= backward.at(0.5).y;
            Some(if forward_is_upper == upper {
                forward
            } else {
                backward
            })
        }
        (forward, backward) => forward.or(backward),
    }
}

/// Part of a closed `outline` from distance `from` to `to`, wrapping past
/// its start.
fn outline_segment(outline: &ContourMeasure, from: f32, to: f32) -> Option<skia::Path> {
    let mut builder = skia::PathBuilder::new();
    if from <= to {
        outline.segment(from, to, &mut builder, true);
    } else {
        outline.segment(from, outline.length(), &mut builder, true);
        outline.segment(0.0, to, &mut builder, false);
    }
    let path = builder.detach();
    (!path.is_empty()).then_some(path)
}

fn distance_to_segment(point: Point, a: Point, b: Point) -> f32 {
    let axis = b - a;
    let squared = axis.dot(axis);
    let t = if squared > 0.0 {
        ((point - a).dot(axis) / squared).clamp(0.0, 1.0)
    } else {
        0.0
    };
    (point - lerp(a, b, t)).length()
}

/// Unit normal pointing to flat `+y` for a unit tangent pointing to flat `+x`.
fn normal(tangent: Vector) -> Vector {
    Vector::new(-tangent.y, tangent.x)
}

fn lerp(a: Point, b: Point, t: f32) -> Point {
    a + (b - a) * t
}

fn cubic_point(p0: Point, p1: Point, p2: Point, p3: Point, t: f32) -> Point {
    let mt = 1.0 - t;
    let a = mt * mt * mt;
    let b = 3.0 * mt * mt * t;
    let c = 3.0 * mt * t * t;
    let d = t * t * t;
    Point::new(
        a * p0.x + b * p1.x + c * p2.x + d * p3.x,
        a * p0.y + b * p1.y + c * p2.y + d * p3.y,
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    const EPS: f32 = 0.5;

    fn line(from: (f32, f32), to: (f32, f32)) -> Path {
        Path::new(vec![Segment::MoveTo(from), Segment::LineTo(to)])
    }

    fn circle(radius: f32) -> Path {
        Path::from_skia_path_accurate(skia::Path::circle((0.0, 0.0), radius, None))
    }

    fn close(a: Point, b: Point) -> bool {
        (a - b).length() < EPS
    }

    #[test]
    fn straight_line_maps_flat_points_onto_it() {
        let warp = TextWarp::new_path(line((10.0, 50.0), (210.0, 50.0)), 0.0, false);
        assert_eq!(warp.layout_width(), Some(200.0));
        assert!(close(
            warp.map_point(Point::new(30.0, 5.0)),
            Point::new(40.0, 55.0)
        ));
    }

    #[test]
    fn straight_line_glyph_has_no_rotation() {
        let warp = TextWarp::new_path(line((0.0, 0.0), (100.0, 0.0)), 0.0, false);
        let xform = warp.glyph_xform(10.0, 0.0, 8.0).unwrap();
        assert!((xform.scos - 1.0).abs() < 1e-3);
        assert!(xform.ssin.abs() < 1e-3);
        assert!(close(Point::new(xform.tx, xform.ty), Point::new(10.0, 0.0)));
    }

    #[test]
    fn start_offset_moves_text_along_the_curve() {
        let warp = TextWarp::new_path(line((0.0, 0.0), (100.0, 0.0)), 0.25, false);
        assert!(close(
            warp.map_point(Point::new(0.0, 0.0)),
            Point::new(25.0, 0.0)
        ));
    }

    #[test]
    fn flip_reverses_direction_and_side() {
        let warp = TextWarp::new_path(line((0.0, 0.0), (100.0, 0.0)), 0.0, true);
        assert!(close(
            warp.map_point(Point::new(10.0, 5.0)),
            Point::new(90.0, -5.0)
        ));
    }

    #[test]
    fn glyph_on_circle_rotates_with_the_tangent() {
        let radius = 50.0;
        let warp = TextWarp::new_path(circle(radius), 0.0, false);
        let length = warp.layout_width().unwrap();
        let quarter = length / 4.0;
        let first = warp.glyph_xform(-1.0, 0.0, 2.0).unwrap();
        let second = warp.glyph_xform(quarter - 1.0, 0.0, 2.0).unwrap();
        let dot = first.scos * second.scos + first.ssin * second.ssin;
        assert!(dot.abs() < 0.05, "quarter turn expected, dot = {dot}");
    }

    #[test]
    fn glyph_past_open_end_is_hidden() {
        let warp = TextWarp::new_path(line((0.0, 0.0), (100.0, 0.0)), 0.0, false);
        assert!(warp.glyph_xform(98.0, 0.0, 10.0).is_none());
    }

    #[test]
    fn glyph_past_closed_end_wraps() {
        let warp = TextWarp::new_path(circle(30.0), 0.0, false);
        let length = warp.layout_width().unwrap();
        let wrapped = warp.glyph_xform(length + 3.0, 0.0, 2.0).unwrap();
        let start = warp.glyph_xform(3.0, 0.0, 2.0).unwrap();
        assert!(close(
            Point::new(wrapped.tx, wrapped.ty),
            Point::new(start.tx, start.ty)
        ));
    }

    #[test]
    fn invert_point_round_trips_on_a_curve() {
        let curve = Path::new(vec![
            Segment::MoveTo((0.0, 100.0)),
            Segment::CurveTo(((40.0, 0.0), (160.0, 0.0), (200.0, 100.0))),
        ]);
        let warp = TextWarp::new_path(curve, 0.1, false);
        for flat in [
            Point::new(5.0, -12.0),
            Point::new(60.0, 0.0),
            Point::new(120.0, 18.0),
        ] {
            let inverted = warp.invert_point(warp.map_point(flat)).unwrap();
            assert!(close(inverted, flat), "{flat:?} -> {inverted:?}");
        }
    }

    #[test]
    fn invert_point_round_trips_near_a_corner() {
        let curve = Path::new(vec![
            Segment::MoveTo((0.0, 0.0)),
            Segment::LineTo((100.0, 0.0)),
            Segment::LineTo((100.0, 100.0)),
        ]);
        let warp = TextWarp::new_path(curve, 0.0, false);
        let flat = Point::new(90.0, 4.0);
        let inverted = warp.invert_point(warp.map_point(flat)).unwrap();
        assert!(close(inverted, flat), "{inverted:?}");
    }

    #[test]
    fn transform_moves_the_curve() {
        let mut warp = TextWarp::new_path(line((0.0, 0.0), (100.0, 0.0)), 0.0, false);
        warp.transform(&Matrix::translate((20.0, 30.0)));
        assert!(close(
            warp.map_point(Point::new(0.0, 0.0)),
            Point::new(20.0, 30.0)
        ));
    }

    #[test]
    fn warp_path_bends_a_rect_on_a_circle() {
        let warp = TextWarp::new_path(circle(50.0), 0.0, false);
        let rect = skia::Path::rect(skia::Rect::from_xywh(0.0, -10.0, 40.0, 10.0), None);
        let bent = warp.warp_path(&rect);
        assert!(bent.count_points() > 4);
        let bounds = bent.bounds();
        assert!(bounds.width() > 0.0 && bounds.height() > 0.0);
    }

    fn flat_box() -> skia::Rect {
        skia::Rect::from_xywh(0.0, -20.0, 200.0, 40.0)
    }

    fn envelope(curve: Path) -> TextWarp {
        TextWarp::new_envelope(curve)
            .expect("envelope")
            .framed(flat_box())
            .into_owned()
    }

    fn two_lines(top: [(f32, f32); 2], bottom: [(f32, f32); 2]) -> Path {
        Path::new(vec![
            Segment::MoveTo(top[0]),
            Segment::LineTo(top[1]),
            Segment::MoveTo(bottom[0]),
            Segment::LineTo(bottom[1]),
        ])
    }

    #[test]
    fn straight_edges_make_a_perspective() {
        // Bottom edge drawn right to left: edges run left to right anyway.
        let warp = envelope(two_lines(
            [(40.0, 0.0), (160.0, 0.0)],
            [(200.0, 100.0), (0.0, 100.0)],
        ));
        assert!(warp.projective().is_some());
        assert!(close(
            warp.map_point(Point::new(0.0, -20.0)),
            Point::new(40.0, 0.0)
        ));
        assert!(close(
            warp.map_point(Point::new(200.0, -20.0)),
            Point::new(160.0, 0.0)
        ));
        assert!(close(
            warp.map_point(Point::new(200.0, 20.0)),
            Point::new(200.0, 100.0)
        ));
        assert!(close(
            warp.map_point(Point::new(0.0, 20.0)),
            Point::new(0.0, 100.0)
        ));

        let flat = Point::new(70.0, 5.0);
        assert!(close(
            warp.invert_point(warp.map_point(flat)).unwrap(),
            flat
        ));
    }

    #[test]
    fn a_circle_splits_into_its_upper_and_lower_halves() {
        let warp = envelope(circle(100.0));
        assert!(warp.projective().is_none());
        assert!(warp.bends_glyphs());

        let top_middle = warp.map_point(Point::new(100.0, -20.0));
        let bottom_middle = warp.map_point(Point::new(100.0, 20.0));
        assert!(close(top_middle, Point::new(0.0, -100.0)), "{top_middle:?}");
        assert!(
            close(bottom_middle, Point::new(0.0, 100.0)),
            "{bottom_middle:?}"
        );
        // The left end of the text block sits on the circle's left end.
        assert!(warp.map_point(Point::new(0.0, 0.0)).x < -95.0);
    }

    #[test]
    fn a_rect_splits_at_its_corners() {
        let rect = Path::from_skia_path_accurate(skia::Path::rect(
            skia::Rect::from_xywh(10.0, 10.0, 100.0, 50.0),
            None,
        ));
        let warp = envelope(rect);
        assert!(close(
            warp.map_point(Point::new(0.0, -20.0)),
            Point::new(10.0, 10.0)
        ));
        assert!(close(
            warp.map_point(Point::new(200.0, -20.0)),
            Point::new(110.0, 10.0)
        ));
        assert!(close(
            warp.map_point(Point::new(200.0, 20.0)),
            Point::new(110.0, 60.0)
        ));
        assert!(close(
            warp.map_point(Point::new(0.0, 20.0)),
            Point::new(10.0, 60.0)
        ));
    }

    #[test]
    fn a_point_in_a_curved_envelope_goes_back_to_its_flat_spot() {
        let warp = envelope(circle(100.0));
        let flat = Point::new(130.0, 8.0);
        let found = warp.invert_point(warp.map_point(flat)).unwrap();
        assert!(close(found, flat), "{found:?}");
    }

    #[test]
    fn an_open_single_curve_is_no_envelope() {
        assert!(TextWarp::new_envelope(line((0.0, 0.0), (100.0, 0.0))).is_none());
    }

    #[test]
    fn an_envelope_keeps_the_box_width_and_bends_whole_glyphs() {
        let warp = envelope(circle(100.0));
        assert_eq!(warp.layout_width(), None);
        assert!(warp.glyph_xform(10.0, 0.0, 8.0).is_none());
    }

    #[test]
    fn moving_an_envelope_moves_its_edges() {
        let mut warp = envelope(circle(100.0));
        let before = warp.map_point(Point::new(100.0, -20.0));
        warp.transform(&Matrix::translate((30.0, 40.0)));
        let after = warp.map_point(Point::new(100.0, -20.0));
        assert!(close(after, before + Vector::new(30.0, 40.0)), "{after:?}");
    }
}
