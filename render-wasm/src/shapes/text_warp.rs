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
use std::rc::Rc;

use skia_safe::{self as skia, ContourMeasure, ContourMeasureIter, Matrix, Point, RSXform, Vector};

use super::{Path, Segment};

/// Largest distance, in output units, between a bent outline and the lines
/// that draw it, when no device scale is known.
pub const DEFAULT_TOLERANCE: f32 = 0.25;
/// Halvings of one outline segment while bending it.
const MAX_SUBDIVISIONS: u32 = 10;
/// Samples used to find the nearest curve point before refining it.
const MIN_INVERT_SAMPLES: usize = 64;
/// Grid size, steps, step size and stop distance when finding a point of a
/// patch.
const PATCH_GRID: usize = 16;
const NEWTON_STEPS: usize = 12;
const NEWTON_DELTA: f32 = 1e-3;
const NEWTON_TOLERANCE: f32 = 1e-3;
const INVERT_SAMPLE_STEP: f32 = 2.0;
const INVERT_REFINE_STEPS: usize = 24;
/// Step of the finite differences that give the local affine map.
const AFFINE_STEP: f32 = 0.5;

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
    /// and bottom edges, else the largest closed contour gives them, column
    /// by column. `None` when `curve` gives no edges.
    pub fn new_envelope(curve: Path) -> Option<Self> {
        EnvelopeWarp::new(&curve).map(Self::Envelope)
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

    /// Affine map that matches the warp around the flat point `flat`.
    pub fn local_affine(&self, flat: Point) -> Matrix {
        let origin = self.map_point(flat);
        let along_x =
            (self.map_point(flat + Vector::new(AFFINE_STEP, 0.0)) - origin) * (1.0 / AFFINE_STEP);
        let along_y =
            (self.map_point(flat + Vector::new(0.0, AFFINE_STEP)) - origin) * (1.0 / AFFINE_STEP);
        let mut matrix = Matrix::new_all(
            along_x.x, along_y.x, origin.x, along_x.y, along_y.y, origin.y, 0.0, 0.0, 1.0,
        );
        matrix.pre_translate((-flat.x, -flat.y));
        matrix
    }

    /// Bends `flat` through the warp. Each bent segment stays within
    /// `tolerance` (output units) of its true shape.
    pub fn warp_path(&self, flat: &skia::Path, tolerance: f32) -> skia::Path {
        let segments = Path::from_skia_path(flat.clone());
        let mut builder = skia::PathBuilder::new();
        let mut last = Point::default();
        let mut start = Point::default();

        for segment in segments.segments() {
            match *segment {
                Segment::MoveTo((x, y)) => {
                    last = Point::new(x, y);
                    start = last;
                    builder.move_to(self.map_point(last));
                }
                Segment::LineTo((x, y)) => {
                    let (from, end) = (last, Point::new(x, y));
                    self.add_bent(&mut builder, &|t| lerp(from, end, t), tolerance, 1);
                    last = end;
                }
                Segment::CurveTo((c1, c2, (x, y))) => {
                    let c1 = Point::new(c1.0, c1.1);
                    let c2 = Point::new(c2.0, c2.1);
                    let (from, end) = (last, Point::new(x, y));
                    self.add_bent(
                        &mut builder,
                        &|t| cubic_point(from, c1, c2, end, t),
                        tolerance,
                        2,
                    );
                    last = end;
                }
                Segment::Close => {
                    if last != start {
                        let from = last;
                        self.add_bent(&mut builder, &|t| lerp(from, start, t), tolerance, 1);
                    }
                    builder.close();
                    last = start;
                }
            }
        }

        let mut path = builder.detach();
        path.set_fill_type(flat.fill_type());
        path
    }

    /// Bounds of the flat `rect` once bent. `anchor` is the flat point the
    /// warp origin stands for.
    pub fn bend_rect(&self, rect: skia::Rect, anchor: Point) -> skia::Rect {
        let flat = skia::Path::rect(rect.with_offset((-anchor.x, -anchor.y)), None);
        *self.warp_path(&flat, DEFAULT_TOLERANCE).bounds()
    }

    /// Adds the bent flat curve `point_at` (t in 0..1) to `builder`, halving
    /// it at least `min_splits` times and until it is within `tolerance`.
    fn add_bent(
        &self,
        builder: &mut skia::PathBuilder,
        point_at: &dyn Fn(f32) -> Point,
        tolerance: f32,
        min_splits: u32,
    ) {
        let from = (0.0, self.map_point(point_at(0.0)));
        let to = (1.0, self.map_point(point_at(1.0)));
        self.subdivide(builder, point_at, from, to, tolerance, min_splits, 0);
    }

    #[allow(clippy::too_many_arguments)]
    fn subdivide(
        &self,
        builder: &mut skia::PathBuilder,
        point_at: &dyn Fn(f32) -> Point,
        (t0, p0): (f32, Point),
        (t1, p1): (f32, Point),
        tolerance: f32,
        min_splits: u32,
        depth: u32,
    ) {
        let tm = (t0 + t1) * 0.5;
        let pm = self.map_point(point_at(tm));
        let split = depth < min_splits
            || (depth < MAX_SUBDIVISIONS && distance_to_segment(pm, p0, p1) > tolerance);
        if split {
            let middle = (tm, pm);
            self.subdivide(
                builder,
                point_at,
                (t0, p0),
                middle,
                tolerance,
                min_splits,
                depth + 1,
            );
            self.subdivide(
                builder,
                point_at,
                middle,
                (t1, p1),
                tolerance,
                min_splits,
                depth + 1,
            );
        } else {
            builder.line_to(p1);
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
        let samples = MIN_INVERT_SAMPLES.max((length / INVERT_SAMPLE_STEP) as usize);
        let distance = nearest(
            |d| {
                contour
                    .pos_tan(d)
                    .map(|(p, _)| (p - point).length())
                    .unwrap_or(f32::MAX)
            },
            0.0,
            length,
            samples,
        );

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

/// Distance between the points that describe an envelope edge, and the
/// bounds on their number.
const EDGE_STEP: f32 = 0.5;
const MIN_EDGE_POINTS: usize = 16;
const MAX_EDGE_POINTS: usize = 4096;
/// Distance between samples taken along a closed outline to find its
/// columns, and the bounds on their number.
const OUTLINE_STEP: f32 = 0.25;
const MIN_OUTLINE_SAMPLES: usize = 256;
const MAX_OUTLINE_SAMPLES: usize = 8192;
/// An edge is straight when its length is this close to its chord.
const STRAIGHT_TOLERANCE: f32 = 0.001;
/// An open contour whose ends are this close is a loop, as the workspace
/// reads subpaths.
const LOOP_TOLERANCE: f32 = 0.1;

/// One edge of an envelope as evenly spaced points, from left to right.
#[derive(Debug, Clone)]
struct Edge {
    points: Rc<Vec<Point>>,
    straight: bool,
}

impl Edge {
    fn new(points: Vec<Point>) -> Option<Self> {
        if points.len() < 2 {
            return None;
        }
        let length: f32 = points
            .windows(2)
            .map(|pair| (pair[1] - pair[0]).length())
            .sum();
        let chord = (points[points.len() - 1] - points[0]).length();
        Some(Self {
            straight: length - chord <= length * STRAIGHT_TOLERANCE,
            points: Rc::new(points),
        })
    }

    /// Points evenly spaced along `contour`, in its own direction.
    fn along(contour: &ContourMeasure) -> Option<Self> {
        let length = contour.length();
        let count = point_count(length);
        let points = (0..count)
            .filter_map(|i| {
                let distance = length * i as f32 / (count - 1) as f32;
                contour.pos_tan(distance).map(|(point, _)| point)
            })
            .collect();
        Self::new(points)
    }

    fn reversed(mut self) -> Self {
        Rc::make_mut(&mut self.points).reverse();
        self
    }

    fn start(&self) -> Point {
        self.points[0]
    }

    fn end(&self) -> Point {
        self.points[self.points.len() - 1]
    }

    /// Point at share `u` (clamped to 0..1) of the edge.
    fn at(&self, u: f32) -> Point {
        let last = self.points.len() - 1;
        let position = u.clamp(0.0, 1.0) * last as f32;
        let index = (position.floor() as usize).min(last - 1);
        lerp(
            self.points[index],
            self.points[index + 1],
            position - index as f32,
        )
    }

    /// Share of the chord from the start to the end at the foot of `point`.
    fn chord_share(&self, point: Point) -> f32 {
        let chord = self.end() - self.start();
        let squared = chord.dot(chord);
        if squared > 0.0 {
            (point - self.start()).dot(chord) / squared
        } else {
            0.0
        }
    }

    fn transform(&mut self, transform: &Matrix) {
        for point in Rc::make_mut(&mut self.points).iter_mut() {
            *point = transform.map_point(*point);
        }
    }
}

fn point_count(length: f32) -> usize {
    ((length / EDGE_STEP).ceil() as usize + 1).clamp(MIN_EDGE_POINTS, MAX_EDGE_POINTS)
}

/// How the flat block is spread between the two edges.
#[derive(Debug, Clone, Copy, PartialEq)]
enum EnvelopeKind {
    /// Two open edges matched by length: moving their ends gives a
    /// perspective, and curving them keeps the same spacing.
    Paired,
    /// The top and bottom of a closed outline, matched by `x`. Used when
    /// the outline cannot be cut into four sides.
    Columns,
    /// A closed outline cut into four sides at the points nearest the
    /// corners of its bounds, so the edges of the flat box land on it.
    Patch,
}

/// Text block stretched between a top and a bottom edge.
#[derive(Debug, Clone)]
pub struct EnvelopeWarp {
    top: Edge,
    bottom: Edge,
    kind: EnvelopeKind,
    /// Left and right sides of a patch, from top to bottom.
    sides: Option<(Edge, Edge)>,
    flat_box: skia::Rect,
    /// Perspective from the flat box to the corners of paired edges, and
    /// its inverse.
    corners: Option<(Matrix, Matrix)>,
    /// The whole map when it is a perspective.
    perspective: Option<Matrix>,
}

impl EnvelopeWarp {
    fn new(curve: &Path) -> Option<Self> {
        let (top, bottom, kind, sides) = envelope_edges(curve)?;
        Some(Self {
            top,
            bottom,
            kind,
            sides,
            flat_box: skia::Rect::new_empty(),
            corners: None,
            perspective: None,
        })
    }

    fn framed(&self, flat_box: skia::Rect) -> Self {
        let src = [
            Point::new(flat_box.left, flat_box.top),
            Point::new(flat_box.right, flat_box.top),
            Point::new(flat_box.right, flat_box.bottom),
            Point::new(flat_box.left, flat_box.bottom),
        ];
        let dst = [
            self.top.start(),
            self.top.end(),
            self.bottom.end(),
            self.bottom.start(),
        ];
        let to_corners = Matrix::from_poly_to_poly(&src, &dst);
        let straight = self.top.straight && self.bottom.straight;

        let (corners, perspective) = match self.kind {
            EnvelopeKind::Paired => {
                let corners = to_corners.and_then(|matrix| Some((matrix, matrix.invert()?)));
                (
                    corners,
                    corners.filter(|_| straight).map(|(matrix, _)| matrix),
                )
            }
            EnvelopeKind::Columns | EnvelopeKind::Patch => {
                let parallel = (dst[1] - dst[0] - (dst[2] - dst[3])).length() < LOOP_TOLERANCE;
                let sides_straight = self
                    .sides
                    .as_ref()
                    .is_none_or(|(left, right)| left.straight && right.straight);
                (
                    None,
                    to_corners.filter(|_| straight && sides_straight && parallel),
                )
            }
        };

        Self {
            flat_box,
            corners,
            perspective,
            ..self.clone()
        }
    }

    fn transform(&mut self, transform: &Matrix) {
        self.top.transform(transform);
        self.bottom.transform(transform);
        if let Some((left, right)) = &mut self.sides {
            left.transform(transform);
            right.transform(transform);
        }
        if !self.flat_box.is_empty() {
            *self = self.framed(self.flat_box);
        }
    }

    /// Share of the flat box width at flat `x`. `None` for an empty box.
    fn share_x(&self, x: f32) -> Option<f32> {
        let flat_box = self.flat_box;
        (flat_box.width() > 0.0 && flat_box.height() > 0.0)
            .then(|| (x - flat_box.left) / flat_box.width())
    }

    /// Ends of the column at flat `x` on the corner quad.
    fn chord_column(&self, matrix: &Matrix, x: f32) -> (Point, Point) {
        (
            matrix.map_point(Point::new(x, self.flat_box.top)),
            matrix.map_point(Point::new(x, self.flat_box.bottom)),
        )
    }

    /// Top and bottom ends of the column at flat `x`.
    fn column(&self, x: f32) -> Option<(Point, Point)> {
        let u = self.share_x(x)?;
        Some(match &self.corners {
            Some((matrix, _)) => {
                let (top, bottom) = self.chord_column(matrix, x);
                (
                    self.top.at(self.top.chord_share(top)),
                    self.bottom.at(self.bottom.chord_share(bottom)),
                )
            }
            None => (self.top.at(u), self.bottom.at(u)),
        })
    }

    /// Share of the way down its column of the flat point `flat`.
    fn column_share(&self, flat: Point) -> f32 {
        match &self.corners {
            Some((matrix, _)) => {
                let (top, bottom) = self.chord_column(matrix, flat.x);
                let axis = bottom - top;
                let squared = axis.dot(axis);
                if squared > 0.0 {
                    (matrix.map_point(flat) - top).dot(axis) / squared
                } else {
                    0.0
                }
            }
            None => (flat.y - self.flat_box.top) / self.flat_box.height(),
        }
    }

    /// Flat `y` at `share` of the way down the column at flat `x`.
    fn column_y(&self, x: f32, share: f32) -> f32 {
        match &self.corners {
            Some((matrix, inverse)) => {
                let (top, bottom) = self.chord_column(matrix, x);
                inverse.map_point(lerp(top, bottom, share)).y
            }
            None => self.flat_box.top + share * self.flat_box.height(),
        }
    }

    /// Shares across and down the flat box of `flat`. `None` for an empty
    /// box.
    fn box_shares(&self, flat: Point) -> Option<(f32, f32)> {
        let u = self.share_x(flat.x)?;
        Some((u, (flat.y - self.flat_box.top) / self.flat_box.height()))
    }

    /// Point of the patch at shares `u` across and `v` down: the four sides
    /// blended, less the blend of the corners (a Coons patch).
    fn patch_point(&self, (left, right): &(Edge, Edge), u: f32, v: f32) -> Point {
        let corners = lerp(
            lerp(self.top.start(), self.top.end(), u),
            lerp(self.bottom.start(), self.bottom.end(), u),
            v,
        );
        let across = lerp(left.at(v), right.at(v), u);
        lerp(self.top.at(u), self.bottom.at(u), v) + (across - corners)
    }

    /// Shares `u` and `v` of the patch point nearest `point`: the nearest
    /// point of a grid, then Newton steps.
    fn invert_patch(&self, sides: &(Edge, Edge), point: Point) -> (f32, f32) {
        let at = |u: f32, v: f32| self.patch_point(sides, u, v);
        let grid = (0..=PATCH_GRID).flat_map(|i| {
            (0..=PATCH_GRID)
                .map(move |j| (i as f32 / PATCH_GRID as f32, j as f32 / PATCH_GRID as f32))
        });
        let (mut u, mut v) = grid
            .min_by(|a, b| {
                (at(a.0, a.1) - point)
                    .length()
                    .total_cmp(&(at(b.0, b.1) - point).length())
            })
            .unwrap_or((0.5, 0.5));

        for _ in 0..NEWTON_STEPS {
            let found = at(u, v);
            let error = point - found;
            if error.length() < NEWTON_TOLERANCE {
                break;
            }
            let hu = if u > 0.5 { -NEWTON_DELTA } else { NEWTON_DELTA };
            let hv = if v > 0.5 { -NEWTON_DELTA } else { NEWTON_DELTA };
            let du = (at(u + hu, v) - found) * (1.0 / hu);
            let dv = (at(u, v + hv) - found) * (1.0 / hv);
            let det = du.x * dv.y - du.y * dv.x;
            if det.abs() <= f32::EPSILON {
                break;
            }
            u += (error.x * dv.y - error.y * dv.x) / det;
            v += (du.x * error.y - du.y * error.x) / det;
        }
        (u, v)
    }

    fn map_point(&self, flat: Point) -> Point {
        if let Some(matrix) = &self.perspective {
            return matrix.map_point(flat);
        }
        if let Some(sides) = &self.sides {
            return match self.box_shares(flat) {
                Some((u, v)) => self.patch_point(sides, u, v),
                None => flat,
            };
        }
        let Some((top, bottom)) = self.column(flat.x) else {
            return flat;
        };
        lerp(top, bottom, self.column_share(flat))
    }

    fn invert_point(&self, point: Point) -> Option<Point> {
        if let Some(matrix) = &self.perspective {
            return matrix.invert().map(|inverse| inverse.map_point(point));
        }
        let flat_box = self.flat_box;
        self.share_x(flat_box.left)?;
        if let Some(sides) = &self.sides {
            let (u, v) = self.invert_patch(sides, point);
            return Some(Point::new(
                flat_box.left + u * flat_box.width(),
                flat_box.top + v * flat_box.height(),
            ));
        }

        let x_at = |u: f32| flat_box.left + u * flat_box.width();
        let u = nearest(
            |u| {
                self.column(x_at(u))
                    .map(|(top, bottom)| distance_to_segment(point, top, bottom))
                    .unwrap_or(f32::MAX)
            },
            0.0,
            1.0,
            MIN_INVERT_SAMPLES * 2,
        );

        let x = x_at(u);
        let (top, bottom) = self.column(x)?;
        let axis = bottom - top;
        let squared = axis.dot(axis);
        let share = if squared > 0.0 {
            (point - top).dot(axis) / squared
        } else {
            0.0
        };
        Some(Point::new(x, self.column_y(x, share)))
    }
}

type EnvelopeEdges = (Edge, Edge, EnvelopeKind, Option<(Edge, Edge)>);

/// Top and bottom edges of `curve`, and the sides of a patch. Two open
/// contours are the edges as drawn: the first is the top, and the bottom
/// runs the same way. Else the largest closed contour is cut into four
/// sides, or into columns when that fails.
fn envelope_edges(curve: &Path) -> Option<EnvelopeEdges> {
    let path = curve.to_skia_path(None);
    let contours: Vec<ContourMeasure> = ContourMeasureIter::new(&path, false, None).collect();

    if contours.len() >= 2 && !contours.iter().any(is_loop) {
        let top = Edge::along(&contours[0])?;
        let bottom = Edge::along(&contours[1])?;
        let runs_against = (top.end() - top.start()).dot(bottom.end() - bottom.start()) < 0.0;
        let bottom = if runs_against {
            bottom.reversed()
        } else {
            bottom
        };
        return Some((top, bottom, EnvelopeKind::Paired, None));
    }

    let outline = contours
        .iter()
        .filter(|contour| is_loop(contour))
        .max_by(|a, b| bounds_area(a).total_cmp(&bounds_area(b)))?;
    if let Some((top, right, bottom, left)) = patch_edges(outline) {
        return Some((top, bottom, EnvelopeKind::Patch, Some((left, right))));
    }
    let (top, bottom) = column_edges(outline)?;
    Some((top, bottom, EnvelopeKind::Columns, None))
}

/// The closed `outline` cut at its points nearest the corners of its
/// bounds, as its top (left to right), right (top to bottom), bottom (left
/// to right) and left (top to bottom) sides. `None` when those points do
/// not go round the outline in order.
fn patch_edges(outline: &ContourMeasure) -> Option<(Edge, Edge, Edge, Edge)> {
    let length = outline.length();
    let count = ((length / EDGE_STEP) as usize).clamp(MIN_OUTLINE_SAMPLES, MAX_OUTLINE_SAMPLES);
    let samples: Vec<Point> = (0..count)
        .filter_map(|i| {
            outline
                .pos_tan(length * i as f32 / count as f32)
                .map(|(point, _)| point)
        })
        .collect();
    let n = samples.len();
    let bounds = skia::Rect::bounds_or_empty(&samples);
    if n < 4 || bounds.width() <= 0.0 || bounds.height() <= 0.0 {
        return None;
    }

    let nearest_to = |corner: Point| {
        (0..n).min_by(|&a, &b| {
            (samples[a] - corner)
                .length()
                .total_cmp(&(samples[b] - corner).length())
        })
    };
    let tl = nearest_to(Point::new(bounds.left, bounds.top))?;
    let tr = nearest_to(Point::new(bounds.right, bounds.top))?;
    let br = nearest_to(Point::new(bounds.right, bounds.bottom))?;
    let bl = nearest_to(Point::new(bounds.left, bounds.bottom))?;

    let ahead = |from: usize, to: usize| (to + n - from) % n;
    let piece = |from: usize, to: usize| {
        let mut points: Vec<Point> = (0..=ahead(from, to))
            .map(|step| samples[(from + step) % n])
            .collect();
        if points.len() == 1 {
            points.push(points[0]);
        }
        Edge::new(points)
    };

    let (to_tr, to_br, to_bl) = (ahead(tl, tr), ahead(tl, br), ahead(tl, bl));
    if to_tr <= to_br && to_br <= to_bl {
        Some((
            piece(tl, tr)?,
            piece(tr, br)?,
            piece(br, bl)?.reversed(),
            piece(bl, tl)?.reversed(),
        ))
    } else if to_bl <= to_br && to_br <= to_tr {
        Some((
            piece(tr, tl)?.reversed(),
            piece(br, tr)?.reversed(),
            piece(bl, br)?,
            piece(tl, bl)?,
        ))
    } else {
        None
    }
}

fn is_loop(contour: &ContourMeasure) -> bool {
    if contour.is_closed() {
        return true;
    }
    match (contour.pos_tan(0.0), contour.pos_tan(contour.length())) {
        (Some((start, _)), Some((end, _))) => (end - start).length() < LOOP_TOLERANCE,
        _ => false,
    }
}

fn bounds_area(contour: &ContourMeasure) -> f32 {
    let mut builder = skia::PathBuilder::new();
    let _ = contour.get_segment(0.0, contour.length(), &mut builder, true);
    let bounds = *builder.detach().bounds();
    bounds.width() * bounds.height()
}

/// The highest and lowest outline points of each column across the width
/// of a closed `outline`, as its top and bottom edges.
fn column_edges(outline: &ContourMeasure) -> Option<(Edge, Edge)> {
    let length = outline.length();
    let count = ((length / OUTLINE_STEP) as usize).clamp(MIN_OUTLINE_SAMPLES, MAX_OUTLINE_SAMPLES);
    let samples: Vec<Point> = (0..count)
        .filter_map(|i| {
            outline
                .pos_tan(length * i as f32 / count as f32)
                .map(|(point, _)| point)
        })
        .collect();
    let first = *samples.first()?;
    let min_x = samples.iter().map(|p| p.x).fold(f32::MAX, f32::min);
    let max_x = samples.iter().map(|p| p.x).fold(f32::MIN, f32::max);
    let width = max_x - min_x;
    if width <= 0.0 {
        return None;
    }

    let columns = point_count(width);
    let step = width / (columns - 1) as f32;
    let mut tops = vec![f32::MAX; columns];
    let mut bottoms = vec![f32::MIN; columns];

    let next = samples.iter().skip(1).chain(std::iter::once(&first));
    for (a, b) in samples.iter().zip(next) {
        let (low, high) = (a.x.min(b.x), a.x.max(b.x));
        let first_column = ((low - min_x) / step - 1e-3).ceil().max(0.0) as usize;
        let last_column = (((high - min_x) / step + 1e-3).floor() as usize).min(columns - 1);
        for column in first_column..=last_column {
            let x = min_x + column as f32 * step;
            let dx = b.x - a.x;
            let (upper, lower) = if dx.abs() > f32::EPSILON {
                let y = a.y + (b.y - a.y) * ((x - a.x) / dx).clamp(0.0, 1.0);
                (y, y)
            } else {
                (a.y.min(b.y), a.y.max(b.y))
            };
            tops[column] = tops[column].min(upper);
            bottoms[column] = bottoms[column].max(lower);
        }
    }

    // A column no outline segment reached takes its neighbour's ends.
    for column in 1..columns {
        if tops[column] == f32::MAX {
            tops[column] = tops[column - 1];
            bottoms[column] = bottoms[column - 1];
        }
    }
    for column in (0..columns - 1).rev() {
        if tops[column] == f32::MAX {
            tops[column] = tops[column + 1];
            bottoms[column] = bottoms[column + 1];
        }
    }
    if tops[0] == f32::MAX {
        return None;
    }

    let edge = |ys: &[f32]| {
        Edge::new(
            ys.iter()
                .enumerate()
                .map(|(i, y)| Point::new(min_x + i as f32 * step, *y))
                .collect(),
        )
    };
    Some((edge(&tops)?, edge(&bottoms)?))
}

/// Parameter in `low..=high` where `distance` is smallest: sampled, then
/// narrowed around the best sample.
fn nearest(distance: impl Fn(f32) -> f32, low: f32, high: f32, samples: usize) -> f32 {
    let step = (high - low) / samples as f32;
    let mut best = low;
    let mut best_distance = f32::MAX;
    for i in 0..=samples {
        let t = low + i as f32 * step;
        let d = distance(t);
        if d < best_distance {
            best = t;
            best_distance = d;
        }
    }

    let mut a = (best - step).max(low);
    let mut b = (best + step).min(high);
    for _ in 0..INVERT_REFINE_STEPS {
        let first = a + (b - a) / 3.0;
        let second = b - (b - a) / 3.0;
        if distance(first) < distance(second) {
            b = second;
        } else {
            a = first;
        }
    }
    (a + b) * 0.5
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
        let bent = warp.warp_path(&rect, DEFAULT_TOLERANCE);
        assert!(bent.count_points() > 4);
        let bounds = bent.bounds();
        assert!(bounds.width() > 0.0 && bounds.height() > 0.0);
    }

    /// Largest distance from the circle of `radius` of the middles of the
    /// lines of a flat baseline bent all round it.
    fn worst_gap_on_circle(radius: f32, tolerance: f32) -> f32 {
        let warp = TextWarp::new_path(circle(radius), 0.0, false);
        let mut flat = skia::PathBuilder::new();
        flat.move_to((0.0, 0.0));
        flat.line_to((warp.layout_width().unwrap(), 0.0));
        let bent = warp.warp_path(&flat.detach(), tolerance);
        let points: Vec<Point> = bent.points().to_vec();
        points
            .windows(2)
            .map(|pair| (radius - lerp(pair[0], pair[1], 0.5).length()).abs())
            .fold(0.0, f32::max)
    }

    #[test]
    fn bent_lines_stay_within_the_tolerance() {
        // Cubics draw the circle itself within 0.005 of its radius.
        assert!(worst_gap_on_circle(10.0, 0.25) <= 0.25 + 0.005);
        // Zoomed in eight times, the same bend gets eight times finer.
        assert!(worst_gap_on_circle(10.0, 0.25 / 8.0) <= 0.25 / 8.0 + 0.005);
    }

    #[test]
    fn local_affine_matches_the_warp_near_its_point() {
        let warp = envelope(circle(100.0));
        let flat = Point::new(100.0, 0.0);
        let affine = warp.local_affine(flat);
        let near = flat + Vector::new(1.0, 1.0);
        assert!(close(affine.map_point(flat), warp.map_point(flat)));
        assert!(close(affine.map_point(near), warp.map_point(near)));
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
        // Bottom edge drawn right to left: it runs the way of the top anyway.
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
    fn a_slightly_bent_edge_keeps_the_perspective_spacing() {
        let straight = envelope(two_lines(
            [(40.0, 0.0), (160.0, 0.0)],
            [(0.0, 100.0), (200.0, 100.0)],
        ));
        let bent = envelope(Path::new(vec![
            Segment::MoveTo((40.0, 0.0)),
            Segment::CurveTo(((80.0, -4.0), (120.0, -4.0), (160.0, 0.0))),
            Segment::MoveTo((0.0, 100.0)),
            Segment::LineTo((200.0, 100.0)),
        ]));
        assert!(bent.projective().is_none());
        for flat in [Point::new(50.0, 0.0), Point::new(150.0, 10.0)] {
            let gap = (bent.map_point(flat) - straight.map_point(flat)).length();
            assert!(gap < 2.0, "{flat:?} moved {gap}");
        }
    }

    #[test]
    fn the_first_open_edge_is_the_top_even_below_the_second() {
        // Distorting a text turned upside down keeps it upside down.
        let warp = envelope(two_lines(
            [(200.0, 100.0), (0.0, 100.0)],
            [(200.0, 0.0), (0.0, 0.0)],
        ));
        assert!(close(
            warp.map_point(Point::new(0.0, -20.0)),
            Point::new(200.0, 100.0)
        ));
        assert!(close(
            warp.map_point(Point::new(200.0, 20.0)),
            Point::new(0.0, 0.0)
        ));
    }

    #[test]
    fn a_circle_fills_from_top_to_bottom_and_side_to_side() {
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
    fn the_edges_of_the_text_block_run_along_a_circle() {
        let warp = envelope(circle(100.0));
        let box_ = flat_box();
        for i in 0..=8 {
            let share = i as f32 / 8.0;
            let x = box_.left + share * box_.width();
            let y = box_.top + share * box_.height();
            for flat in [
                Point::new(x, box_.top),
                Point::new(x, box_.bottom),
                Point::new(box_.left, y),
                Point::new(box_.right, y),
            ] {
                let radius = warp.map_point(flat).length();
                assert!((radius - 100.0).abs() < 0.5, "{flat:?} at {radius}");
            }
        }
        // The sides of the block keep their height instead of meeting in a
        // point.
        let left_side = warp.map_point(Point::new(box_.left, box_.bottom))
            - warp.map_point(Point::new(box_.left, box_.top));
        assert!(left_side.length() > 100.0, "{left_side:?}");
    }

    #[test]
    fn a_ring_fills_its_outer_outline() {
        let mut ring = skia::PathBuilder::new();
        ring.add_circle((0.0, 0.0), 100.0, None);
        ring.add_circle((0.0, 0.0), 40.0, None);
        let warp = envelope(Path::from_skia_path_accurate(ring.detach()));
        let top_middle = warp.map_point(Point::new(100.0, -20.0));
        assert!(close(top_middle, Point::new(0.0, -100.0)), "{top_middle:?}");
    }

    #[test]
    fn two_closed_contours_are_no_pair_of_edges() {
        let mut two = skia::PathBuilder::new();
        two.add_circle((0.0, 0.0), 50.0, None);
        two.add_circle((200.0, 0.0), 80.0, None);
        let warp = envelope(Path::from_skia_path_accurate(two.detach()));
        // The larger circle alone holds the text.
        let left = warp.map_point(Point::new(0.0, 0.0));
        assert!(close(left, Point::new(120.0, 0.0)), "{left:?}");
    }

    #[test]
    fn a_point_in_a_curved_envelope_goes_back_to_its_flat_spot() {
        let warp = envelope(circle(100.0));
        let flat = Point::new(130.0, 8.0);
        let found = warp.invert_point(warp.map_point(flat)).unwrap();
        assert!(close(found, flat), "{found:?}");
    }

    #[test]
    fn a_point_between_curved_paired_edges_goes_back_to_its_flat_spot() {
        let warp = envelope(Path::new(vec![
            Segment::MoveTo((0.0, 20.0)),
            Segment::CurveTo(((60.0, -20.0), (140.0, 40.0), (200.0, 0.0))),
            Segment::MoveTo((20.0, 120.0)),
            Segment::LineTo((180.0, 100.0)),
        ]));
        let flat = Point::new(80.0, 6.0);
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
