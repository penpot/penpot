//! Maps flat text layout onto another shape.
//!
//! Flat coordinates are relative to the text start: `x` is the distance
//! along the laid-out line from the text origin and `y` the offset from the
//! first line's baseline (positive down). Renderers, bounds and the text
//! editor only use the methods of [`TextWarp`], so they do not depend on the
//! kind of warp.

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
}

impl TextWarp {
    pub fn new_path(curve: Path, start_offset: f32, flip: bool) -> Self {
        Self::Path(PathWarp::new(curve, start_offset, flip))
    }

    /// Width the flat text is laid out with.
    pub fn layout_width(&self) -> Option<f32> {
        match self {
            Self::Path(warp) => warp.layout_width(),
        }
    }

    pub fn map_point(&self, flat: Point) -> Point {
        match self {
            Self::Path(warp) => warp.map_point(flat),
        }
    }

    pub fn invert_point(&self, point: Point) -> Option<Point> {
        match self {
            Self::Path(warp) => warp.invert_point(point),
        }
    }

    /// Transform for a glyph whose left edge is at `left` on a line whose
    /// baseline is `baseline` (flat coordinates). `None` hides the glyph.
    pub fn glyph_xform(&self, left: f32, baseline: f32, advance: f32) -> Option<RSXform> {
        match self {
            Self::Path(warp) => warp.glyph_xform(left, baseline, advance),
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
}
