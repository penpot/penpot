use rustc_hash::FxHashMap;

use crate::math::{self, Bounds, Point, Vector};
use crate::shapes::Shape;
use crate::state::ShapesPoolRef;
use crate::uuid::Uuid;

pub const MIN_SIZE: f32 = 0.01;

pub trait GetBounds {
    fn find(&self, shape: &Shape) -> Bounds;
}

impl GetBounds for FxHashMap<Uuid, Bounds> {
    fn find(&self, shape: &Shape) -> Bounds {
        self.get(&shape.id).copied().unwrap_or(shape.bounds())
    }
}

/// Whether a flex layout has a child it places (see `Shape::is_in_flow`).
pub fn has_in_flow_children(shape: &Shape, shapes: ShapesPoolRef) -> bool {
    shape
        .children_ids_iter(true)
        .filter_map(|id| shapes.get(id))
        .any(Shape::is_in_flow)
}

/// Whether a layout has a child that is not absolute. Hidden children count,
/// as in the CLJS layout.
pub fn has_non_absolute_children(shape: &Shape, shapes: ShapesPoolRef) -> bool {
    shape
        .children_ids_iter(true)
        .filter_map(|id| shapes.get(id))
        .any(|child| !child.is_absolute())
}

/// The size of a board sized by its content once its own minimum and maximum sizes apply,
/// as in CSS: the minimum wins over a smaller maximum. A maximum never goes below `MIN_SIZE`.
pub fn clamp_size(size: f32, min: Option<f32>, max: Option<f32>) -> f32 {
    let size = max.map_or(size, |max| f32::min(size, f32::max(max, MIN_SIZE)));
    min.map_or(size, |min| f32::max(size, min))
}

/// The signed deviation along `axis` (a unit vector) of `actual` from `computed`, when it is
/// within the error of measuring edges in `f32` at the coordinates of `actual`: two ulps,
/// with the magnitude weighted by the axis. A larger deviation is a real change.
///
/// A real change spread over many children at less than that per child cannot be told
/// apart from measuring error and is absorbed: far from the origin, a gap edit of under
/// two ulps (a 0.01 px edit beyond about y = 42,000) does not add up along the track. A
/// resize of the board is not affected, because its children move with it first.
pub fn within_measuring_error(axis: Vector, actual: Point, computed: Point) -> Option<f32> {
    let deviation = axis.dot(actual - computed);
    let magnitude = axis.x.abs() * actual.x.abs() + axis.y.abs() * actual.y.abs();
    (deviation.abs() <= math::f32_noise(2.0, magnitude)).then_some(deviation)
}
