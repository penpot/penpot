use skia_safe as skia;

use crate::shapes::modifiers::common::MIN_SIZE;

pub mod bools;

pub type Rect = skia::Rect;
pub type Matrix = skia::Matrix;
pub type Vector = skia::Vector;
pub type Point = skia::Point;
pub type Size = skia::Size;

const THRESHOLD: f32 = 0.001;

pub trait VectorExt {
    fn new_points(a: &Point, b: &Point) -> Vector;
}

impl VectorExt for Vector {
    // Creates a vector from two points
    fn new_points(from: &Point, to: &Point) -> Vector {
        Vector::new(to.x - from.x, to.y - from.y)
    }
}

pub fn is_close_to(current: f32, value: f32) -> bool {
    (current - value).abs() <= THRESHOLD
}

#[allow(dead_code)]
pub fn are_close_points(a: impl Into<(f32, f32)>, b: impl Into<(f32, f32)>) -> bool {
    let (a_x, a_y) = a.into();
    let (b_x, b_y) = b.into();

    is_close_to(a_x, b_x) && is_close_to(a_y, b_y)
}

#[allow(dead_code)]
pub fn is_close_matrix(m: &Matrix, other: &Matrix) -> bool {
    is_close_to(m.scale_x(), other.scale_x())
        && is_close_to(m.scale_y(), other.scale_y())
        && is_close_to(m.translate_x(), other.translate_x())
        && is_close_to(m.translate_y(), other.translate_y())
        && is_close_to(m.skew_x(), other.skew_x())
        && is_close_to(m.skew_y(), other.skew_y())
}

pub fn identitish(m: &Matrix) -> bool {
    is_close_to(m.scale_x(), 1.0)
        && is_close_to(m.scale_y(), 1.0)
        && is_close_to(m.translate_x(), 0.0)
        && is_close_to(m.translate_y(), 0.0)
        && is_close_to(m.skew_x(), 0.0)
        && is_close_to(m.skew_y(), 0.0)
}

/// The noise of `ulps` `f32` ulps at coordinates up to `magnitude`.
pub fn f32_noise(ulps: f32, magnitude: f32) -> f32 {
    ulps * f32::EPSILON * magnitude
}

/// Whether `transform` moves no corner of `bounds` further than the noise of
/// `f32` coordinates at that magnitude: four ulps of the largest corner
/// coordinate, kept between `THRESHOLD` and `MIN_SIZE`. A NaN transform is
/// never negligible. The `MIN_SIZE` cap keeps real moves above it; past about
/// 65,000 px two ulps exceed it, so noise there is not caught.
pub fn is_negligible_transform(bounds: &Bounds, transform: &Matrix) -> bool {
    let corners = bounds.points();
    let magnitude = corners
        .iter()
        .fold(0.0, |max, p| f32::max(max, f32::max(p.x.abs(), p.y.abs())));
    let tolerance = f32_noise(4.0, magnitude).clamp(THRESHOLD, MIN_SIZE);

    corners
        .iter()
        .all(|p| Point::distance(*p, transform.map_point(*p)) <= tolerance)
}

pub fn is_move_only_matrix(m: &Matrix) -> bool {
    is_close_to(m.scale_x(), 1.0)
        && is_close_to(m.scale_y(), 1.0)
        && is_close_to(m.skew_x(), 0.0)
        && is_close_to(m.skew_y(), 0.0)
}

#[derive(Debug, Copy, Clone, PartialEq)]
pub struct Bounds {
    pub nw: Point,
    pub ne: Point,
    pub se: Point,
    pub sw: Point,
}

fn vec_min_max(arr: &Vec<Option<f32>>) -> Option<(f32, f32)> {
    let mut minv: Option<f32> = None;
    let mut maxv: Option<f32> = None;

    for it in arr {
        if let Some(it) = *it {
            match minv {
                None => minv = Some(it),
                Some(n) => minv = Some(f32::min(it, n)),
            }
            match maxv {
                None => maxv = Some(it),
                Some(n) => maxv = Some(f32::max(it, n)),
            }
        }
    }

    Some((minv?, maxv?))
}

impl Bounds {
    pub fn new(nw: Point, ne: Point, se: Point, sw: Point) -> Self {
        Self { nw, ne, se, sw }
    }

    pub fn join_bounds(bounds: &[Bounds]) -> Self {
        let (min_x, min_y, max_x, max_y) =
            bounds
                .iter()
                .fold((f32::MAX, f32::MAX, f32::MIN, f32::MIN), {
                    |(min_x, min_y, max_x, max_y), bound| {
                        (
                            f32::min(bound.min_x(), min_x),
                            f32::min(bound.min_y(), min_y),
                            f32::max(bound.max_x(), max_x),
                            f32::max(bound.max_y(), max_y),
                        )
                    }
                });

        Self::new(
            Point::new(min_x, min_y),
            Point::new(max_x, min_y),
            Point::new(max_x, max_y),
            Point::new(min_x, max_y),
        )
    }

    pub fn horizontal_vec(&self) -> Vector {
        Vector::new_points(&self.nw, &self.ne)
    }

    pub fn vertical_vec(&self) -> Vector {
        Vector::new_points(&self.nw, &self.sw)
    }

    pub fn hv(&self, scalar: f32) -> Vector {
        let mut hv = self.horizontal_vec();
        hv.normalize();
        hv.scale(scalar);
        hv
    }

    pub fn vv(&self, scalar: f32) -> Vector {
        let mut vv = self.vertical_vec();
        vv.normalize();
        vv.scale(scalar);
        vv
    }

    pub fn width(&self) -> f32 {
        Point::distance(self.nw, self.ne)
    }

    /// The same bounds with each side at least `min` long, as the selrect
    /// of a flat shape keeps a minimum size. A flat side grows from `nw`,
    /// perpendicular to the other side, or along its axis when both are flat.
    pub fn with_min_size(&self, min: f32) -> Self {
        let (width, height) = (self.width(), self.height());
        if width >= min && height >= min {
            return *self;
        }

        let h = self.horizontal_vec();
        let v = self.vertical_vec();
        let (h_dir, v_dir) = match (width > 0.0, height > 0.0) {
            (true, true) => (h * (1.0 / width), v * (1.0 / height)),
            (true, false) => (h * (1.0 / width), Vector::new(-h.y / width, h.x / width)),
            (false, true) => (Vector::new(v.y / height, -v.x / height), v * (1.0 / height)),
            (false, false) => (Vector::new(1.0, 0.0), Vector::new(0.0, 1.0)),
        };
        let h = h_dir * f32::max(min, width);
        let v = v_dir * f32::max(min, height);

        Self::new(self.nw, self.nw + h, self.nw + h + v, self.nw + v)
    }

    pub fn height(&self) -> f32 {
        Point::distance(self.nw, self.sw)
    }

    pub fn transform(&self, mtx: &Matrix) -> Self {
        Self {
            nw: mtx.map_point(self.nw),
            ne: mtx.map_point(self.ne),
            se: mtx.map_point(self.se),
            sw: mtx.map_point(self.sw),
        }
    }

    pub fn transform_mut(&mut self, mtx: &Matrix) {
        self.nw = mtx.map_point(self.nw);
        self.ne = mtx.map_point(self.ne);
        self.se = mtx.map_point(self.se);
        self.sw = mtx.map_point(self.sw);
    }

    // FIXME: this looks like this should be a try_from static method or similar
    pub fn box_bounds(&self, other: &Self) -> Option<Self> {
        self.with_points(other.points())
    }

    // FIXME: this looks like this should be a try_from static method or similar
    pub fn with_points(&self, points: Vec<Point>) -> Option<Self> {
        let hv = self.horizontal_vec();
        let vv = self.vertical_vec();

        let hr = Ray::new(self.nw, hv);
        let vr = Ray::new(self.nw, vv);

        let (min_ht, max_ht) = vec_min_max(
            &points
                .iter()
                .map(|p| intersect_rays_t(&hr, &Ray::new(*p, vv)))
                .collect(),
        )?;

        let (min_vt, max_vt) = vec_min_max(
            &points
                .iter()
                .map(|p| intersect_rays_t(&vr, &Ray::new(*p, hv)))
                .collect(),
        )?;

        let nw = intersect_rays(&Ray::new(hr.t(min_ht), vv), &Ray::new(vr.t(min_vt), hv))?;
        let ne = intersect_rays(&Ray::new(hr.t(max_ht), vv), &Ray::new(vr.t(min_vt), hv))?;
        let sw = intersect_rays(&Ray::new(hr.t(min_ht), vv), &Ray::new(vr.t(max_vt), hv))?;
        let se = intersect_rays(&Ray::new(hr.t(max_ht), vv), &Ray::new(vr.t(max_vt), hv))?;

        Some(Self { nw, ne, se, sw })
    }

    pub fn points(&self) -> Vec<Point> {
        vec![self.nw, self.ne, self.se, self.sw]
    }

    pub fn left(&self, p: Point) -> f32 {
        let hr = Ray::new(p, self.horizontal_vec());
        let vr = Ray::new(self.nw, self.vertical_vec());

        let mut result = if let Some(project_point) = intersect_rays(&hr, &vr) {
            Point::distance(project_point, p)
        } else {
            0.0
        };

        if vr.is_positive_side(&p) {
            result = -result;
        }

        if self.mirrored() {
            result = -result;
        }

        result
    }

    pub fn right(&self, p: Point) -> f32 {
        let hr = Ray::new(p, self.horizontal_vec());
        let vr = Ray::new(self.ne, self.vertical_vec());

        let mut result = if let Some(project_point) = intersect_rays(&hr, &vr) {
            Point::distance(project_point, p)
        } else {
            0.0
        };

        if !vr.is_positive_side(&p) {
            result = -result;
        }

        if self.mirrored() {
            result = -result;
        }

        result
    }

    pub fn top(&self, p: Point) -> f32 {
        let vr = Ray::new(p, self.vertical_vec());
        let hr = Ray::new(self.nw, self.horizontal_vec());

        let mut result = if let Some(project_point) = intersect_rays(&vr, &hr) {
            Point::distance(project_point, p)
        } else {
            0.0
        };

        if !hr.is_positive_side(&p) {
            result = -result;
        }

        if self.mirrored() {
            result = -result;
        }

        result
    }

    pub fn bottom(&self, p: Point) -> f32 {
        let vr = Ray::new(p, self.vertical_vec());
        let hr = Ray::new(self.sw, self.horizontal_vec());

        let mut result = if let Some(project_point) = intersect_rays(&vr, &hr) {
            Point::distance(project_point, p)
        } else {
            0.0
        };

        if hr.is_positive_side(&p) {
            result = -result;
        }

        if self.mirrored() {
            result = -result;
        }

        result
    }

    pub fn center(&self) -> Point {
        // Calculates the centroid of the four points
        Point::new(
            self.nw.x + (self.se.x - self.nw.x) / 2.0,
            self.nw.y + (self.se.y - self.nw.y) / 2.0,
        )
    }

    pub fn transform_matrix(&self) -> Option<Matrix> {
        let w2 = self.width() / 2.0;
        let h2 = self.height() / 2.0;

        let s1x = -w2;
        let s1y = -h2;
        let s2x = w2;
        let s2y = -h2;
        let s4x = -w2;
        let s4y = h2;

        let d1x = self.nw.x;
        let d1y = self.nw.y;
        let d2x = self.ne.x;
        let d2y = self.ne.y;
        let d4x = self.sw.x;
        let d4y = self.sw.y;

        // TODO: Check how fast is to calculate here the invert matrix
        let mut target_points_matrix = Matrix::new_all(d1x, d2x, d4x, d1y, d2y, d4y, 1.0, 1.0, 1.0);
        let source_points_matrix = Matrix::new_all(s1x, s2x, s4x, s1y, s2y, s4y, 1.0, 1.0, 1.0);

        let source_points_matrix_inv = source_points_matrix.invert()?;
        target_points_matrix.pre_concat(&source_points_matrix_inv);

        // Ignore translations
        target_points_matrix.set_translate_x(0.0);
        target_points_matrix.set_translate_y(0.0);

        Some(target_points_matrix)
    }

    /// Whether the box is a mirror image of an upright one: its matrix's
    /// determinant is negative. Unlike the signs of the diagonal, this holds
    /// for a box turned a quarter, whose diagonal is float noise.
    pub fn mirrored(&self) -> bool {
        let m = self.transform_matrix().unwrap_or_default();
        m.scale_x() * m.scale_y() - m.skew_x() * m.skew_y() < 0.0
    }

    pub fn to_rect(self) -> Rect {
        Rect::from_ltrb(self.min_x(), self.min_y(), self.max_x(), self.max_y())
    }

    pub fn from_rect(r: &Rect) -> Self {
        let [nw, ne, se, sw] = r.to_quad(None);
        Self::new(nw, ne, se, sw)
    }

    pub fn min_x(&self) -> f32 {
        self.nw.x.min(self.ne.x).min(self.sw.x).min(self.se.x)
    }

    pub fn min_y(&self) -> f32 {
        self.nw.y.min(self.ne.y).min(self.sw.y).min(self.se.y)
    }

    pub fn max_x(&self) -> f32 {
        self.nw.x.max(self.ne.x).max(self.sw.x).max(self.se.x)
    }

    pub fn max_y(&self) -> f32 {
        self.nw.y.max(self.ne.y).max(self.sw.y).max(self.se.y)
    }
}

#[derive(Debug, Clone, PartialEq)]
pub struct Ray {
    origin: Point,
    direction: Vector,
}

impl Ray {
    pub fn new(origin: Point, direction: Vector) -> Self {
        Self { origin, direction }
    }

    pub fn t(&self, t: f32) -> Point {
        self.origin + self.direction * t
    }

    pub fn is_positive_side(&self, p: &Point) -> bool {
        let a = self.direction.y;
        let b = -self.direction.x;
        let c = self.direction.x * self.origin.y - self.direction.y * self.origin.x;
        let v = p.x * a + p.y * b + c;
        v < 0.0
    }
}

pub fn intersect_rays_t(ray1: &Ray, ray2: &Ray) -> Option<f32> {
    let p1 = ray1.origin;
    let d1 = ray1.direction;
    let p2 = ray2.origin;
    let d2 = ray2.direction;

    // Calculate the determinant to check if the rays are parallel
    let determinant = d1.cross(d2);
    if determinant.abs() < f32::EPSILON {
        // Parallel rays, no intersection
        return None;
    }

    // Solve for t1 and t2 parameters
    let diff = p2 - p1;

    Some(diff.cross(d2) / determinant)
}

pub fn intersect_rays(ray1: &Ray, ray2: &Ray) -> Option<Point> {
    intersect_rays_t(ray1, ray2).map(|t| ray1.t(t))
}

/*
 * Creates a resizing matrix with width/height relative to the parent
 * box and keepin the same transform as the parent.
 */
pub fn resize_matrix(
    parent_bounds: &Bounds,
    child_bounds: &Bounds,
    new_width: f32,
    new_height: f32,
) -> Matrix {
    let mut result = Matrix::default();

    let safe_scale = |value: f32, base: f32| -> f32 {
        if !value.is_finite() || !base.is_finite() || is_close_to(base, 0.0) {
            1.0
        } else {
            value / base
        }
    };

    let scale_width = safe_scale(new_width, child_bounds.width());
    let scale_height = safe_scale(new_height, child_bounds.height());

    let center = child_bounds.center();
    let mut parent_transform = parent_bounds.transform_matrix().unwrap_or_default();

    parent_transform.post_translate(center);
    parent_transform.pre_translate(-center);

    let parent_transform_inv = &parent_transform.invert().unwrap_or_default();
    let origin = parent_transform_inv.map_point(child_bounds.nw);

    let mut scale = Matrix::scale((scale_width, scale_height));
    scale.post_translate(origin);
    scale.post_concat(&parent_transform);
    scale.pre_translate(-origin);
    scale.pre_concat(parent_transform_inv);
    result.post_concat(&scale);
    result
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_with_min_size_keeps_bounds_with_area() {
        let bounds = Bounds::from_rect(&Rect::from_xywh(10.0, 20.0, 100.0, 50.0));
        assert_eq!(bounds.with_min_size(0.01), bounds);
    }

    #[test]
    fn test_with_min_size_grows_flat_sides() {
        // A board rotated 90 degrees with no height: its vertical side
        // follows the rotation.
        let p = |x, y| Point::new(x, y);
        let flat = Bounds::new(p(0.0, 0.0), p(0.0, 100.0), p(0.0, 100.0), p(0.0, 0.0));
        let grown = flat.with_min_size(0.01);
        assert!(are_close_points((grown.ne.x, grown.ne.y), (0.0, 100.0)));
        assert!(are_close_points((grown.sw.x, grown.sw.y), (-0.01, 0.0)));
        assert!(are_close_points((grown.se.x, grown.se.y), (-0.01, 100.0)));

        let point = Bounds::new(p(5.0, 5.0), p(5.0, 5.0), p(5.0, 5.0), p(5.0, 5.0));
        let grown = point.with_min_size(0.01);
        assert!(are_close_points((grown.se.x, grown.se.y), (5.01, 5.01)));
    }

    #[test]
    fn test_negligible_transform_scales_with_magnitude() {
        let near = Bounds::from_rect(&Rect::from_xywh(10.0, 10.0, 100.0, 50.0));
        let far = Bounds::from_rect(&Rect::from_xywh(0.0, 38000.0, 100.0, 600.0));
        let tall = Bounds::from_rect(&Rect::from_xywh(0.0, 0.0, 100.0, 38000.0));
        let up = |dy| Matrix::translate((0.0, dy));

        assert!(is_negligible_transform(&near, &Matrix::new_identity()));
        assert!(is_negligible_transform(&near, &up(0.0005)));
        assert!(!is_negligible_transform(&near, &up(0.002)));
        assert!(is_negligible_transform(&far, &up(0.002)));
        assert!(!is_negligible_transform(&far, &up(0.02)));
        assert!(is_negligible_transform(
            &tall,
            &Matrix::scale((1.0, 1.0 + 1e-7))
        ));
        assert!(!is_negligible_transform(&far, &Matrix::scale((1.0, 1.01))));
        assert!(!is_negligible_transform(&near, &up(f32::NAN)));
    }

    #[test]
    fn test_ray_parameter() {
        let r = Ray::new(Point::new(0.0, 0.0), Vector::new(0.5, 0.5));
        assert_eq!(r.t(1.0), Point::new(0.5, 0.5));
        assert_eq!(r.t(2.0), Point::new(1.0, 1.0));
        assert_eq!(r.t(-2.0), Point::new(-1.0, -1.0));
    }

    #[test]
    fn test_intersect() {
        // Test Cases for Ray-Ray Intersections
        // Simple Intersection at (2, 2)
        let r1 = Ray::new(Point::new(0.0, 0.0), Vector::new(1.0, 1.0));
        let r2 = Ray::new(Point::new(0.0, 4.0), Vector::new(1.0, -1.0));
        assert_eq!(intersect_rays(&r1, &r2), Some(Point::new(2.0, 2.0)));

        // Parallel Rays (No Intersection)
        let r1 = Ray::new(Point::new(0.0, 0.0), Vector::new(1.0, 1.0));
        let r2 = Ray::new(Point::new(0.0, 2.0), Vector::new(1.0, 1.0));
        assert_eq!(intersect_rays(&r1, &r2), None);

        // Coincident Rays (Infinite Intersections)
        let r1 = Ray::new(Point::new(0.0, 0.0), Vector::new(1.0, 1.0));
        let r2 = Ray::new(Point::new(1.0, 1.0), Vector::new(1.0, 1.0));
        assert_eq!(intersect_rays(&r1, &r2), None);

        let r1 = Ray::new(Point::new(1.0, 0.0), Vector::new(2.0, 1.0));
        let r2 = Ray::new(Point::new(4.0, 4.0), Vector::new(-1.0, -1.0));
        assert_eq!(intersect_rays(&r1, &r2), Some(Point::new(-1.0, -1.0)));

        let r1 = Ray::new(Point::new(1.0, 1.0), Vector::new(3.0, 2.0));
        let r2 = Ray::new(Point::new(4.0, 0.0), Vector::new(-2.0, 3.0));
        assert_eq!(
            intersect_rays(&r1, &r2),
            Some(Point::new(2.6153846, 2.0769231))
        );
    }

    #[test]
    fn test_vec_min_max() {
        assert_eq!(None, vec_min_max(&vec![]));
        assert_eq!(None, vec_min_max(&vec![None, None]));
        assert_eq!(Some((1.0, 1.0)), vec_min_max(&vec![None, Some(1.0)]));
        assert_eq!(
            Some((0.0, 1.0)),
            vec_min_max(&vec![
                Some(0.3),
                None,
                Some(0.0),
                Some(0.7),
                Some(1.0),
                Some(0.1)
            ])
        );
    }

    #[test]
    fn test_box_bounds() {
        let b1 = Bounds::new(
            Point::new(1.0, 5.0),
            Point::new(5.0, 5.0),
            Point::new(5.0, 1.0),
            Point::new(1.0, 1.0),
        );
        let b2 = Bounds::new(
            Point::new(3.0, 4.0),
            Point::new(4.0, 3.0),
            Point::new(3.0, 2.0),
            Point::new(2.0, 3.0),
        );
        let result = b1.box_bounds(&b2);
        assert_eq!(
            Some(Bounds::new(
                Point::new(2.0, 4.0),
                Point::new(4.0, 4.0),
                Point::new(4.0, 2.0),
                Point::new(2.0, 2.0),
            )),
            result
        )
    }

    #[test]
    fn test_bounds_distances() {
        let b1 = Bounds::new(
            Point::new(1.0, 1.0),
            Point::new(8.0, 1.0),
            Point::new(8.0, 10.0),
            Point::new(1.0, 10.0),
        );
        assert_eq!(b1.left(Point::new(4.0, 8.0)), 3.0);
        assert_eq!(b1.top(Point::new(4.0, 8.0)), 7.0);
        assert_eq!(b1.right(Point::new(7.0, 6.0),), 1.0);
        assert_eq!(b1.bottom(Point::new(7.0, 6.0),), 4.0);
    }

    #[test]
    fn test_bounds_distances_of_a_turned_and_flipped_box() {
        // A 100x100 box at (100, 100) turned a quarter around its center, then
        // flipped horizontally around it: the turn leaves its matrix's diagonal
        // at float noise, so only its determinant tells that it is mirrored.
        let center = Point::new(150.0, 150.0);
        let mut turn = Matrix::rotate_deg(90.0);
        turn.pre_translate(Vector::new(-center.x, -center.y));
        turn.post_translate(Vector::new(center.x, center.y));
        let mut flip = Matrix::scale((-1.0, 1.0));
        flip.pre_translate(Vector::new(-center.x, -center.y));
        flip.post_translate(Vector::new(center.x, center.y));

        let rect = Rect::from_xywh(100.0, 100.0, 100.0, 100.0);
        let turned = Bounds::from_rect(&rect).transform(&turn);
        let flipped = turned.transform(&flip);
        let child = Bounds::from_rect(&Rect::from_xywh(120.0, 130.0, 10.0, 10.0));

        assert!(!turned.mirrored());
        assert!(flipped.mirrored());

        // the child flipped with its box keeps its distances to the box's sides
        let flipped_child = child.transform(&turn).transform(&flip);
        let turned_child = child.transform(&turn);
        assert!((turned.left(turned_child.nw) - flipped.left(flipped_child.nw)).abs() < 0.01);
        assert!((turned.top(turned_child.nw) - flipped.top(flipped_child.nw)).abs() < 0.01);
        assert!((turned.right(turned_child.ne) - flipped.right(flipped_child.ne)).abs() < 0.01);
        assert!((turned.bottom(turned_child.sw) - flipped.bottom(flipped_child.sw)).abs() < 0.01);
    }

    #[test]
    fn test_transform_matrix() {
        let b = Bounds::new(
            Point::new(0.0, 0.0),
            Point::new(50.0, 0.0),
            Point::new(50.0, 50.0),
            Point::new(0.0, 50.0),
        );

        assert_eq!(b.width(), 50.0);
        assert_eq!(b.height(), 50.0);
        assert_eq!(b.transform_matrix().unwrap(), Matrix::default());

        let b = Bounds::new(
            Point::new(-25.0, 1.0),
            Point::new(1.0, -34.5),
            Point::new(27.0, 1.0),
            Point::new(1.0, 36.5),
        );

        assert!((b.width() - 44.0).abs() <= 0.1);
        assert!((b.height() - 44.0).abs() <= 0.1);

        let m = b.transform_matrix().unwrap();
        assert!((m.scale_x() - 0.59).abs() <= 0.1);
        assert!((m.skew_y() - -0.81).abs() <= 0.1);
        assert!((m.skew_x() - 0.59).abs() <= 0.1);
        assert!((m.scale_y() - 0.81).abs() <= 0.1);
        assert!((m.translate_x() - 0.0).abs() <= 0.1);
        assert!((m.translate_y() - 0.0).abs() <= 0.1);
    }
}
