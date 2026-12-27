use rustc_hash::{FxHashMap, FxHashSet};
use std::collections::VecDeque;

mod constraints;
mod flex_layout;

pub mod common;
pub mod grid_layout;

use crate::math::{self as math, bools, identitish, is_close_to, Bounds, Matrix, Point};
use common::GetBounds;

use crate::error::Result;
use crate::shapes;
use crate::shapes::{
    ConstraintH, ConstraintV, Frame, Group, GrowType, Layout, Modifier, PixelPrecision, Shape,
    TransformEntry, TransformEntrySource, Type,
};
use crate::state::{ShapesPoolRef, State};
use crate::uuid::Uuid;
use crate::{get_render_state, has_render_state};

#[allow(clippy::too_many_arguments)]
fn propagate_children(
    shape: &Shape,
    shapes: ShapesPoolRef,
    parent_bounds_before: &Bounds,
    parent_bounds_after: &Bounds,
    transform: Matrix,
    bounds: &FxHashMap<Uuid, Bounds>,
) -> Result<VecDeque<Modifier>> {
    let mut result = VecDeque::new();

    // We use the identity transform as a mark that a reflow is needed.
    // It's needed to be propagated to its children.
    if identitish(&transform) {
        for child_id in shape.children_ids_iter(true) {
            result.push_back(Modifier::transform_propagate(*child_id, transform));
        }
        return Ok(result);
    }

    for child_id in shape.children_ids_iter(true) {
        let Some(child) = shapes.get(child_id) else {
            continue;
        };

        let child_bounds = bounds.find(child);

        let constraint_h = match &shape.shape_type {
            Type::Frame(Frame {
                layout: Some(_), ..
            }) => {
                if child.is_absolute() {
                    child.constraint_h(ConstraintH::Left)
                } else {
                    ConstraintH::Left
                }
            }
            Type::Frame(_) => child.constraint_h(ConstraintH::Left),
            _ => child.constraint_h(ConstraintH::Scale),
        };

        let constraint_v = match &shape.shape_type {
            Type::Frame(Frame {
                layout: Some(_), ..
            }) => {
                if child.is_absolute() {
                    child.constraint_v(ConstraintV::Top)
                } else {
                    ConstraintV::Top
                }
            }
            Type::Frame(_) => child.constraint_v(ConstraintV::Top),
            _ => child.constraint_v(ConstraintV::Scale),
        };

        let transform = constraints::propagate_shape_constraints(
            parent_bounds_before,
            parent_bounds_after,
            &child_bounds,
            constraint_h,
            constraint_v,
            transform,
            child.ignore_constraints,
        )?;

        result.push_back(Modifier::transform_propagate(*child_id, transform));
    }

    Ok(result)
}

fn calculate_group_bounds(
    shape: &Shape,
    shapes: ShapesPoolRef,
    bounds: &FxHashMap<Uuid, Bounds>,
) -> Option<Bounds> {
    let shape_bounds = bounds.find(shape);
    let mut result = Vec::<Point>::new();

    for child_id in shape.children_ids_iter(true) {
        let Some(child) = shapes.get(child_id) else {
            continue;
        };

        let child_bounds = bounds.find(child);
        result.append(&mut child_bounds.points());
    }
    shape_bounds.with_points(result)
}

fn calculate_masked_group_bounds(
    shape: &Shape,
    shapes: ShapesPoolRef,
    bounds: &FxHashMap<Uuid, Bounds>,
) -> Option<Bounds> {
    let mask = shape.mask_id().and_then(|id| shapes.get(&id))?;
    Some(bounds.find(mask))
}

fn calculate_bool_bounds(
    shape: &Shape,
    shapes: ShapesPoolRef,
    bounds: &FxHashMap<Uuid, Bounds>,
    modifiers: &FxHashMap<Uuid, Matrix>,
) -> Option<Bounds> {
    let shape_bounds = bounds.find(shape);
    let children_ids = shape.children_ids(true);

    let Type::Bool(bool_data) = &shape.shape_type else {
        return Some(shape_bounds);
    };

    let mut subtree = shapes.subtree(&shape.id);
    subtree.set_modifiers(modifiers.clone());

    let mut path = bools::bool_from_shapes(bool_data.bool_type, &children_ids, &subtree);

    // the path's extent along the axes of the bool's bounds, as a turned
    // bool keeps its orientation
    let hv = shape_bounds.hv(1.0);
    let vv = shape_bounds.vv(1.0);
    let axes = Matrix::new_all(hv.x, vv.x, 0.0, hv.y, vv.y, 0.0, 0.0, 0.0, 1.0);
    let finite = [hv.x, hv.y, vv.x, vv.y].iter().all(|v| v.is_finite());
    match axes.invert().filter(|_| finite) {
        Some(inverse) => {
            path.transform(&inverse);
            let points = path
                .bounds()
                .points()
                .into_iter()
                .map(|p| axes.map_point(p))
                .collect();
            shape_bounds.with_points(points)
        }
        None => Some(path.bounds()),
    }
}

/// Which parts of the geometry a pixel-grid correction rounds: only the ones
/// the transform changes, so a move keeps its dimensions and a resize keeps
/// its anchored corner.
#[derive(PartialEq, Debug, Clone, Copy)]
struct SnapGeometry {
    x: bool,
    y: bool,
    width: bool,
    height: bool,
}

impl SnapGeometry {
    /// Flags the properties that differ between the two bounds. The axis mask
    /// in `precision` applies to the position only.
    fn new(before: &Bounds, after: &Bounds, precision: PixelPrecision) -> Self {
        SnapGeometry {
            x: precision.rounds_x() && !is_close_to(before.min_x(), after.min_x()),
            y: precision.rounds_y() && !is_close_to(before.min_y(), after.min_y()),
            width: !is_close_to(before.width(), after.width()),
            height: !is_close_to(before.height(), after.height()),
        }
    }

    fn resized(&self) -> bool {
        self.width || self.height
    }

    fn any(&self) -> bool {
        self.x || self.y || self.resized()
    }
}

/// Rounds a transform so the parts of the shape the gesture changed land on
/// the pixel grid, leaving everything else exactly where it is. `before` is
/// the shape bounds the transform starts from and `bounds` the result.
fn set_pixel_precision(
    transform: &mut Matrix,
    before: &Bounds,
    bounds: &mut Bounds,
    snap: SnapGeometry,
) {
    // A move sets the translation to the whole-pixel target minus the start,
    // instead of adding a correction to the entry translation: at large
    // coordinates each `f32` addition would leave a sub-pixel remainder.
    // `snap` is not checked for a resize: a translation cannot change the
    // size, but `f32` bounds that cross a power of two can measure a
    // different width or height after the move.
    if transform.is_translate() {
        if snap.x {
            let x = (before.min_x() + transform.translate_x()).round();
            transform.set_translate_x(x - before.min_x());
        }
        if snap.y {
            let y = (before.min_y() + transform.translate_y()).round();
            transform.set_translate_y(y - before.min_y());
        }
        *bounds = before.transform(transform);
        return;
    }

    // Target corner, taken before the size correction: that correction scales
    // about the bounds center, and the translation below undoes the corner
    // displacement it causes. An unsnapped axis targets its own value.
    let x = if snap.x {
        bounds.min_x().round()
    } else {
        bounds.min_x()
    };
    let y = if snap.y {
        bounds.min_y().round()
    } else {
        bounds.min_y()
    };

    if snap.resized() {
        let tr = bounds.transform_matrix().unwrap_or_default();
        let tr_inv = tr.invert().unwrap_or_default();

        let width = bounds.width();
        let height = bounds.height();

        // A rounded dimension is never smaller than one pixel.
        let target_width = f32::max(1.0, width.round());
        let target_height = f32::max(1.0, height.round());

        let scale_width = if snap.width && width > 0.1 {
            f32::max(0.01, target_width / width)
        } else {
            1.0
        };
        let scale_height = if snap.height && height > 0.1 {
            f32::max(0.01, target_height / height)
        } else {
            1.0
        };

        if f32::is_finite(scale_width) && f32::is_finite(scale_height) {
            let mut round_transform = Matrix::scale((scale_width, scale_height));
            round_transform.post_concat(&tr);
            round_transform.pre_concat(&tr_inv);
            transform.post_concat(&round_transform);
            bounds.transform_mut(&round_transform);
        }
    }

    let dx = x - bounds.min_x();
    let dy = y - bounds.min_y();

    if f32::is_finite(dx) && f32::is_finite(dy) {
        let round_transform = Matrix::translate((dx, dy));
        transform.post_concat(&round_transform);
        bounds.transform_mut(&round_transform);
    }
}

/// Which axes of `shape` (width, height) its parent layout sizes with Fill.
fn layout_fill_axes(shape: &Shape, shapes: ShapesPoolRef) -> (bool, bool) {
    let in_layout = shape
        .parent_id
        .and_then(|id| shapes.get(&id))
        .is_some_and(|parent| parent.has_layout());
    (
        in_layout && shape.is_layout_horizontal_fill(),
        in_layout && shape.is_layout_vertical_fill(),
    )
}

#[allow(clippy::too_many_arguments)]
fn propagate_transform(
    entry: TransformEntry,
    pixel_precision: PixelPrecision,
    state: &State,
    entries: &mut VecDeque<Modifier>,
    bounds: &mut FxHashMap<Uuid, Bounds>,
    modifiers: &mut FxHashMap<Uuid, Matrix>,
    reflown: &mut FxHashSet<Uuid>,
    reflowed_shapes: &mut FxHashSet<Uuid>,
    pending_reflows: &mut FxHashSet<Uuid>,
) -> Result<()> {
    let Some(shape) = state.shapes.get(&entry.id) else {
        return Ok(());
    };

    let shapes = &state.shapes;
    let shape_bounds_before = bounds.find(shape);
    let mut shape_bounds_after = shape_bounds_before.transform(&entry.transform);

    let mut transform = entry.transform;

    // Only check the text layout when the width/height changes
    if !is_close_to(shape_bounds_before.width(), shape_bounds_after.width())
        || !is_close_to(shape_bounds_before.height(), shape_bounds_after.height())
    {
        if let Type::Text(text_content) = &shape.shape_type {
            let width_changed =
                !is_close_to(shape_bounds_before.width(), shape_bounds_after.width());
            let height_changed =
                !is_close_to(shape_bounds_before.height(), shape_bounds_after.height());
            let resized_selrect = math::Rect::from_xywh(
                shape.selrect.left(),
                shape.selrect.top(),
                shape_bounds_after.width(),
                shape_bounds_after.height(),
            );
            // A Fill axis belongs to the parent layout: keep the size it gave.
            let (fill_width, fill_height) = layout_fill_axes(shape, shapes);
            match text_content.grow_type() {
                GrowType::AutoHeight => {
                    let height_before = text_content.size.height;
                    let measured_height = if width_changed {
                        let mut clone = text_content.clone();
                        clone.update_layout(resized_selrect);
                        clone.size.height
                    } else {
                        height_before
                    };
                    let new_height = if fill_height {
                        shape_bounds_after.height()
                    } else {
                        measured_height
                    };
                    if !fill_height
                        && !is_close_to(height_before, measured_height)
                        && reflowed_shapes.insert(shape.id)
                    {
                        entries.push_back(Modifier::reflow(shape.id, false));

                        if let Some(parent_id) = shape.parent_id {
                            for pid in
                                shapes::all_with_ancestors(&[parent_id], shapes, false).iter()
                            {
                                reflown.remove(pid);
                            }
                        }
                    }
                    let resize_transform = math::resize_matrix(
                        &shape_bounds_after,
                        &shape_bounds_after,
                        shape_bounds_after.width(),
                        new_height,
                    );
                    shape_bounds_after = shape_bounds_after.transform(&resize_transform);
                    transform.post_concat(&resize_transform);
                }
                GrowType::AutoWidth => {
                    let width_before = text_content.width();
                    let height_before = text_content.size.height;
                    let (measured_width, measured_height) = if height_changed {
                        let mut clone = text_content.clone();
                        clone.update_layout(resized_selrect);
                        (clone.width(), clone.size.height)
                    } else {
                        (width_before, height_before)
                    };
                    let new_width = if fill_width {
                        shape_bounds_after.width()
                    } else {
                        measured_width
                    };
                    let new_height = if fill_height {
                        shape_bounds_after.height()
                    } else {
                        measured_height
                    };
                    if ((!fill_width && !is_close_to(width_before, measured_width))
                        || (!fill_height && !is_close_to(height_before, measured_height)))
                        && reflowed_shapes.insert(shape.id)
                    {
                        entries.push_back(Modifier::reflow(shape.id, false));

                        if let Some(parent_id) = shape.parent_id {
                            for pid in
                                shapes::all_with_ancestors(&[parent_id], shapes, false).iter()
                            {
                                reflown.remove(pid);
                            }
                        }
                    }
                    let resize_transform = math::resize_matrix(
                        &shape_bounds_after,
                        &shape_bounds_after,
                        new_width,
                        new_height,
                    );
                    shape_bounds_after = shape_bounds_after.transform(&resize_transform);
                    transform.post_concat(&resize_transform);
                }
                GrowType::Fixed => {}
            }
        }
    }

    if pixel_precision.enabled() {
        let snap = SnapGeometry::new(&shape_bounds_before, &shape_bounds_after, pixel_precision);
        if snap.any() {
            set_pixel_precision(
                &mut transform,
                &shape_bounds_before,
                &mut shape_bounds_after,
                snap,
            );
        }
    }

    if entry.propagate {
        let mut children = propagate_children(
            shape,
            shapes,
            &shape_bounds_before,
            &shape_bounds_after,
            transform,
            bounds,
        )?;
        entries.append(&mut children);
    }

    bounds.insert(shape.id, shape_bounds_after);

    let mut shape_modif = modifiers.get(&shape.id).copied().unwrap_or_default();
    shape_modif.post_concat(&transform);
    modifiers.insert(shape.id, shape_modif);

    let is_resize = !math::is_move_only_matrix(&transform);
    let is_propagate = entry.source == TransformEntrySource::Propagate;

    // If this is a layout and we're only moving don't need to reflow
    if shape.has_layout() && is_resize && pending_reflows.insert(shape.id) {
        entries.push_back(Modifier::reflow(shape.id, false));
    }

    if let Some(parent) = shape.parent_id.and_then(|id| shapes.get(&id)) {
        // When the parent is either a group or a layout we only mark for reflow
        // if the current transformation is not a move propagation.
        // If it's a move propagation we don't need to reflow, the parent is already changed.
        if (parent.has_layout() || parent.is_group_like())
            && (is_resize || !is_propagate)
            && pending_reflows.insert(parent.id)
        {
            entries.push_back(Modifier::reflow(parent.id, false));
        }
    }
    Ok(())
}

#[allow(clippy::too_many_arguments)]
fn propagate_reflow(
    id: &Uuid,
    state: &State,
    entries: &mut VecDeque<Modifier>,
    bounds: &mut FxHashMap<Uuid, Bounds>,
    layout_reflows: &mut FxHashSet<Uuid>,
    reflown: &mut FxHashSet<Uuid>,
    modifiers: &FxHashMap<Uuid, Matrix>,
    pending_reflows: &mut FxHashSet<Uuid>,
) {
    let Some(shape) = state.shapes.get(id) else {
        return;
    };

    let shapes = &state.shapes;

    if reflown.contains(id) {
        return;
    }

    match &shape.shape_type {
        Type::Frame(Frame {
            layout: Some(_), ..
        }) => {
            layout_reflows.insert(*id);
        }
        Type::Group(Group { masked: true }) => {
            // Masked group bounds are the mask shape bounds (first child in stored
            // order, children_ids returns children in reverse order)
            if let Some(shape_bounds) = calculate_masked_group_bounds(shape, shapes, bounds) {
                bounds.insert(shape.id, shape_bounds);
            }
            reflown.insert(*id);
        }
        Type::Group(_) => {
            if let Some(shape_bounds) = calculate_group_bounds(shape, shapes, bounds) {
                bounds.insert(shape.id, shape_bounds);
            }
            reflown.insert(*id);
        }
        Type::Bool(_) => {
            if let Some(shape_bounds) = calculate_bool_bounds(shape, shapes, bounds, modifiers) {
                bounds.insert(shape.id, shape_bounds);
            }
            reflown.insert(*id);
        }
        _ => {}
    }

    if let Some(parent) = shape.parent_id.and_then(|id| shapes.get(&id)) {
        if (parent.has_layout() || parent.is_group_like()) && pending_reflows.insert(parent.id) {
            entries.push_back(Modifier::reflow(parent.id, false));
        }
    }
}

fn propagate_nested_reflows(
    ids: &[Uuid],
    shapes: ShapesPoolRef,
    reflown: &FxHashSet<Uuid>,
    entries: &mut VecDeque<Modifier>,
) {
    for shape in ids.iter().filter_map(|id| shapes.get(id)) {
        for child_id in shape.all_children_iter(shapes, false, false) {
            if !reflown.contains(&child_id) && shapes.get(&child_id).is_some_and(Shape::has_layout)
            {
                entries.push_back(Modifier::reflow(child_id, false));
            }
        }
    }
}

fn reflow_shape(
    id: &Uuid,
    state: &State,
    reflown: &mut FxHashSet<Uuid>,
    entries: &mut VecDeque<Modifier>,
    bounds: &mut FxHashMap<Uuid, Bounds>,
) -> Result<()> {
    let Some(shape) = state.shapes.get(id) else {
        return Ok(());
    };

    let shapes = &state.shapes;

    let Type::Frame(frame_data) = &shape.shape_type else {
        return Ok(());
    };

    if let Some(Layout::FlexLayout(layout_data, flex_data)) = &frame_data.layout {
        let mut children =
            flex_layout::reflow_flex_layout(shape, layout_data, flex_data, shapes, bounds)?;
        entries.append(&mut children);
    } else if let Some(Layout::GridLayout(layout_data, grid_data)) = &frame_data.layout {
        let mut children =
            grid_layout::reflow_grid_layout(shape, layout_data, grid_data, shapes, bounds)?;
        entries.append(&mut children);
    }
    reflown.insert(*id);
    Ok(())
}

/// Propagates a set of transforms through the shape tree, returning one
/// transform per affected shape.
///
/// The transforms are relative to the committed geometry, so callers clear
/// any transform modifier of their own before propagating.
pub fn propagate_modifiers(
    state: &State,
    modifiers: &[TransformEntry],
    pixel_precision: PixelPrecision,
) -> Result<Vec<TransformEntry>> {
    let input_ids: FxHashSet<Uuid> = modifiers.iter().map(|entry| entry.id).collect();
    let mut entries: VecDeque<_> = modifiers
        .iter()
        .map(|entry| {
            // If we receive a identity matrix we force a reflow
            if math::identitish(&entry.transform) {
                Modifier::Reflow(entry.id, false)
            } else {
                Modifier::Transform(*entry, pixel_precision)
            }
        })
        .collect();

    let shapes = &state.shapes;
    let mut modifiers = FxHashMap::<Uuid, Matrix>::default();
    let mut bounds = FxHashMap::<Uuid, Bounds>::default();
    let mut reflown = FxHashSet::<Uuid>::default();
    let mut layout_reflows = FxHashSet::<Uuid>::default();
    // Tracks text shapes that have already triggered a reflow across all outer
    // iterations, preventing oscillation when a parent layout re-emits a
    // transform for the same text shape in a later pass.
    let mut reflowed_shapes = FxHashSet::<Uuid>::default();
    // Tracks reflow ids already queued to avoid flooding entries with
    // duplicate Reflow entries when many children of the same parent
    // are transformed in the same pass.
    let mut pending_reflows = FxHashSet::<Uuid>::default();

    let requested_reflows: Vec<Uuid> = entries
        .iter()
        .filter_map(|modifier| match modifier {
            Modifier::Reflow(id, _) => Some(*id),
            Modifier::Transform(..) => None,
        })
        .collect();
    let interactive = has_render_state() && get_render_state().options.is_interactive_transform();
    let mut nested_layouts_queued = interactive || requested_reflows.is_empty();

    // We first propagate the transforms to the children and then after
    // recalculate the layouts. The layout can create further transforms that
    // we need to re-propagate.
    // In order for loop to eventualy finish, we limit the flex reflow to just
    // one (the reflown set).
    while !entries.is_empty() {
        while let Some(modifier) = entries.pop_front() {
            match modifier {
                Modifier::Transform(entry, pixel) => propagate_transform(
                    entry,
                    pixel,
                    state,
                    &mut entries,
                    &mut bounds,
                    &mut modifiers,
                    &mut reflown,
                    &mut reflowed_shapes,
                    &mut pending_reflows,
                )?,
                Modifier::Reflow(id, force_reflow) => {
                    pending_reflows.remove(&id);
                    if force_reflow {
                        reflown.remove(&id);
                    }

                    propagate_reflow(
                        &id,
                        state,
                        &mut entries,
                        &mut bounds,
                        &mut layout_reflows,
                        &mut reflown,
                        &modifiers,
                        &mut pending_reflows,
                    )
                }
            }
        }
        // We sort the reflows so they are processed deepest-first in the
        // tree structure. This way we can be sure that the children layouts
        // are already reflowed before their parents.
        let mut layout_reflows_vec: Vec<Uuid> =
            std::mem::take(&mut layout_reflows).into_iter().collect();
        layout_reflows_vec.sort_unstable_by(|id_a, id_b| {
            let da = shapes.get_depth(id_a);
            let db = shapes.get_depth(id_b);
            db.cmp(&da)
        });

        // This temporary bounds is necesary so the layouts can be calculated
        // correctly but will be discarded before the next iteration for the
        // bounds to be calculated properly with the modifiers.
        let mut bounds_temp = bounds.clone();

        for id in &layout_reflows_vec {
            if reflown.contains(id) {
                continue;
            }
            reflow_shape(id, state, &mut reflown, &mut entries, &mut bounds_temp)?;
        }

        // A requested reflow also lays out the layouts below it that kept
        // their size, so were skipped: a component sync can leave their
        // children where the layout would not put them.
        if entries.is_empty() && !nested_layouts_queued {
            nested_layouts_queued = true;
            propagate_nested_reflows(&requested_reflows, shapes, &reflown, &mut entries);
        }
    }

    // `f32` layout leaves sub-tolerance noise on shapes the input did not
    // touch; drop it so it is not committed. Shapes the input names keep
    // their transform whatever its size.
    Ok(modifiers
        .iter()
        .filter(|(id, transform)| {
            input_ids.contains(*id)
                || shapes
                    .get(id)
                    .is_none_or(|shape| !math::is_negligible_transform(&shape.bounds(), transform))
        })
        .map(|(key, val)| TransformEntry::from_input(*key, *val))
        .collect())
}

#[cfg(test)]
mod tests {
    use super::*;

    use crate::globals::TestRenderResourcesGuard;
    use crate::math::{Matrix, Point};
    use crate::render::RenderResources;
    use crate::shapes::*;
    use crate::state::ShapesPool;

    #[test]
    fn test_propagate_shape() {
        let parent_id = Uuid::new_v4();

        let shapes = {
            let mut shapes = ShapesPool::new();
            shapes.initialize(10);

            let child_id = Uuid::new_v4();
            let child = shapes.add_shape(child_id);
            child.set_selrect(3.0, 3.0, 2.0, 2.0);

            let parent = shapes.add_shape(parent_id);
            parent.set_shape_type(Type::Group(Group::default()));
            parent.add_child(child_id);
            parent.set_selrect(1.0, 1.0, 5.0, 5.0);

            shapes
        };

        let parent = shapes.get(&parent_id).unwrap();
        let mut transform = Matrix::scale((2.0, 1.5));
        let x = parent.selrect.x();
        let y = parent.selrect.y();
        transform.post_translate(Point::new(x, y));
        transform.pre_translate(Point::new(-x, -y));

        let bounds_before = parent.bounds();
        let bounds_after = bounds_before.transform(&transform);

        let result = propagate_children(
            parent,
            &shapes,
            &bounds_before,
            &bounds_after,
            transform,
            &FxHashMap::default(),
        )
        .unwrap();

        assert_eq!(result.len(), 1);
    }

    #[test]
    fn test_pixel_precision_move_keeps_size() {
        let bounds = Bounds::from_rect(&math::Rect::from_xywh(10.4, 20.6, 100.5, 50.3));
        let mut bounds_after = bounds.transform(&Matrix::translate((5.2, 3.7)));
        let mut transform = Matrix::translate((5.2, 3.7));

        let snap = SnapGeometry::new(&bounds, &bounds_after, PixelPrecision::Both);
        set_pixel_precision(&mut transform, &bounds, &mut bounds_after, snap);

        assert!(is_close_to(bounds_after.width(), 100.5));
        assert!(is_close_to(bounds_after.height(), 50.3));
        assert!(is_close_to(bounds_after.min_x(), 16.0));
        assert!(is_close_to(bounds_after.min_y(), 24.0));
        assert!(math::is_move_only_matrix(&transform));
    }

    #[test]
    fn test_pixel_precision_resize_rounds_size() {
        let bounds = Bounds::from_rect(&math::Rect::from_xywh(10.4, 20.6, 100.5, 50.3));
        let mut bounds_after = bounds.transform(&Matrix::scale((1.1, 1.1)));
        let mut transform = Matrix::scale((1.1, 1.1));

        let snap = SnapGeometry::new(&bounds, &bounds_after, PixelPrecision::Both);
        set_pixel_precision(&mut transform, &bounds, &mut bounds_after, snap);

        assert!(is_close_to(
            bounds_after.width(),
            bounds_after.width().round()
        ));
        assert!(is_close_to(
            bounds_after.height(),
            bounds_after.height().round()
        ));
        assert!(is_close_to(
            bounds_after.min_x(),
            bounds_after.min_x().round()
        ));
        assert!(is_close_to(
            bounds_after.min_y(),
            bounds_after.min_y().round()
        ));
    }

    #[test]
    fn test_propagate_pixel_precision_move_only_rounds_position() {
        let shape_id = Uuid::new_v4();
        let mut state = State::new();
        state.shapes.initialize(10);
        {
            let shape = state.shapes.add_shape(shape_id);
            shape.set_selrect(10.4, 20.6, 110.9, 70.9);
        }

        let entry = TransformEntry::from_input(shape_id, Matrix::translate((5.2, 3.7)));
        let result = propagate_modifiers(&state, &[entry], PixelPrecision::Both).unwrap();

        let transform = result
            .iter()
            .find(|entry| entry.id == shape_id)
            .map(|entry| entry.transform)
            .unwrap();

        let shape = state.shapes.get(&shape_id).unwrap();
        let bounds = shape.bounds().transform(&transform);

        assert!(is_close_to(bounds.width(), 100.5));
        assert!(is_close_to(bounds.height(), 50.3));
        assert!(is_close_to(bounds.min_x(), 16.0));
        assert!(is_close_to(bounds.min_y(), 24.0));
    }

    #[test]
    fn test_propagate_pixel_precision_resize_keeps_anchored_corner() {
        let shape_id = Uuid::new_v4();
        let mut state = State::new();
        state.shapes.initialize(10);
        {
            let shape = state.shapes.add_shape(shape_id);
            shape.set_selrect(10.4, 20.6, 110.4, 70.6);
        }

        // Drag the bottom-right corner in small steps: the top-left corner
        // stays put on every step.
        for step in 1..40 {
            let delta = step as f32 * 0.05;
            let mut resize = Matrix::scale(((100.0 + delta) / 100.0, (50.0 + delta) / 50.0));
            resize.post_translate(Point::new(10.4, 20.6));
            resize.pre_translate(Point::new(-10.4, -20.6));

            let entry = TransformEntry::from_input(shape_id, resize);
            let result = propagate_modifiers(&state, &[entry], PixelPrecision::Both).unwrap();

            let transform = result
                .iter()
                .find(|entry| entry.id == shape_id)
                .map(|entry| entry.transform)
                .unwrap();

            let shape = state.shapes.get(&shape_id).unwrap();
            let bounds = shape.bounds().transform(&transform);

            assert!(
                is_close_to(bounds.min_x(), 10.4) && is_close_to(bounds.min_y(), 20.6),
                "corner moved to ({}, {}) at delta {}",
                bounds.min_x(),
                bounds.min_y(),
                delta
            );
            assert!(is_close_to(bounds.width(), bounds.width().round()));
            assert!(is_close_to(bounds.height(), bounds.height().round()));
        }
    }

    #[test]
    fn test_pixel_precision_only_x_leaves_y_untouched() {
        let bounds = Bounds::from_rect(&math::Rect::from_xywh(10.4, 20.6, 100.5, 50.3));
        let mut bounds_after = bounds.transform(&Matrix::translate((5.2, 0.0)));
        let mut transform = Matrix::translate((5.2, 0.0));

        let snap = SnapGeometry::new(&bounds, &bounds_after, PixelPrecision::OnlyX);
        set_pixel_precision(&mut transform, &bounds, &mut bounds_after, snap);

        assert!(is_close_to(bounds_after.min_x(), 16.0));
        assert!(is_close_to(bounds_after.min_y(), 20.6));
    }

    #[test]
    fn test_pixel_precision_only_y_leaves_x_untouched() {
        let bounds = Bounds::from_rect(&math::Rect::from_xywh(10.4, 20.6, 100.5, 50.3));
        let mut bounds_after = bounds.transform(&Matrix::translate((0.0, 3.7)));
        let mut transform = Matrix::translate((0.0, 3.7));

        let snap = SnapGeometry::new(&bounds, &bounds_after, PixelPrecision::OnlyY);
        set_pixel_precision(&mut transform, &bounds, &mut bounds_after, snap);

        assert!(is_close_to(bounds_after.min_x(), 10.4));
        assert!(is_close_to(bounds_after.min_y(), 24.0));
    }

    #[test]
    fn test_pixel_precision_resize_never_rounds_below_one_pixel() {
        let bounds = Bounds::from_rect(&math::Rect::from_xywh(10.0, 20.0, 0.4, 0.3));
        let mut bounds_after = bounds.transform(&Matrix::scale((1.5, 1.5)));
        let mut transform = Matrix::scale((1.5, 1.5));

        let snap = SnapGeometry::new(&bounds, &bounds_after, PixelPrecision::Both);
        set_pixel_precision(&mut transform, &bounds, &mut bounds_after, snap);

        assert!(is_close_to(bounds_after.width(), 1.0));
        assert!(is_close_to(bounds_after.height(), 1.0));
    }

    #[test]
    fn test_propagate_pixel_precision_snaps_every_frame_of_a_gesture() {
        let shape_id = Uuid::new_v4();
        let mut state = State::new();
        state.shapes.initialize(10);
        {
            let shape = state.shapes.add_shape(shape_id);
            shape.set_selrect(10.4, 20.6, 110.9, 70.9);
        }

        // One frame of a drag, as the entry point runs it: clear the
        // modifiers, propagate the delta accumulated since the gesture
        // started, then push the result back as the active modifier, which is
        // what the renderer draws.
        let frame = |state: &mut State, delta: f32| {
            state.shapes.clear_transform_modifiers();

            let entry = TransformEntry::from_input(shape_id, Matrix::translate((delta, delta)));
            let result = propagate_modifiers(state, &[entry], PixelPrecision::Both).unwrap();
            let transform = result
                .iter()
                .find(|entry| entry.id == shape_id)
                .map(|entry| entry.transform)
                .unwrap();

            let bounds = state
                .shapes
                .get_raw(&shape_id)
                .unwrap()
                .bounds()
                .transform(&transform);

            state.set_modifiers(FxHashMap::from_iter([(shape_id, transform)]));
            bounds
        };

        // Every frame lands on the pixel grid and keeps the size.
        for step in 1..40 {
            let bounds = frame(&mut state, step as f32 * 0.35);

            assert!(
                is_close_to(bounds.min_x(), bounds.min_x().round())
                    && is_close_to(bounds.min_y(), bounds.min_y().round()),
                "shape landed off the pixel grid at ({}, {}) on frame {}",
                bounds.min_x(),
                bounds.min_y(),
                step
            );
            assert!(is_close_to(bounds.width(), 100.5));
            assert!(is_close_to(bounds.height(), 50.3));
        }
    }

    fn snapped_transform(
        state: &State,
        id: Uuid,
        entry: Matrix,
        precision: PixelPrecision,
    ) -> Matrix {
        let entries = [TransformEntry::from_input(id, entry)];
        let result = propagate_modifiers(state, &entries, precision).unwrap();
        result
            .iter()
            .find(|entry| entry.id == id)
            .map(|entry| entry.transform)
            .unwrap()
    }

    #[test]
    fn test_propagate_pixel_precision_move_far_from_origin_is_exact() {
        let shape_id = Uuid::new_v4();
        let mut state = State::new();
        state.shapes.initialize(10);
        {
            let shape = state.shapes.add_shape(shape_id);
            shape.set_selrect(256.0, 33512.0, 356.0, 33562.0);
        }

        let transform = snapped_transform(
            &state,
            shape_id,
            Matrix::translate((-14.6, 0.3)),
            PixelPrecision::Both,
        );

        assert_eq!(transform.translate_x(), -15.0);
        assert_eq!(transform.translate_y(), 0.0);
    }

    #[test]
    fn test_propagate_pixel_precision_only_x_move_far_from_origin_is_exact() {
        let shape_id = Uuid::new_v4();
        let mut state = State::new();
        state.shapes.initialize(10);
        {
            let shape = state.shapes.add_shape(shape_id);
            shape.set_selrect(256.0, 33512.0, 356.0, 33562.0);
        }

        let transform = snapped_transform(
            &state,
            shape_id,
            Matrix::translate((-14.6, 0.0)),
            PixelPrecision::OnlyX,
        );

        assert_eq!(transform.translate_x(), -15.0);
        assert_eq!(transform.translate_y(), 0.0);
    }

    #[test]
    fn test_propagate_pixel_precision_axis_lock_keeps_the_other_axis_delta() {
        let shape_id = Uuid::new_v4();
        let mut state = State::new();
        state.shapes.initialize(10);
        {
            let shape = state.shapes.add_shape(shape_id);
            shape.set_selrect(256.0, 33512.0, 356.0, 33562.0);
        }

        let only_x = snapped_transform(
            &state,
            shape_id,
            Matrix::translate((-14.6, 0.3)),
            PixelPrecision::OnlyX,
        );
        assert_eq!(only_x.translate_x(), -15.0);
        assert_eq!(only_x.translate_y(), 0.3);

        let only_y = snapped_transform(
            &state,
            shape_id,
            Matrix::translate((0.3, -14.6)),
            PixelPrecision::OnlyY,
        );
        assert_eq!(only_y.translate_x(), 0.3);
        assert_eq!(only_y.translate_y(), -15.0);
    }

    #[test]
    fn test_propagate_pixel_precision_move_across_f32_boundary_keeps_size() {
        let shape_id = Uuid::new_v4();
        let mut state = State::new();
        state.shapes.initialize(10);
        {
            // The edges sit on both sides of 32768, where the f32 step
            // doubles, so the moved bounds measure 100.501953 wide.
            let shape = state.shapes.add_shape(shape_id);
            shape.set_selrect(32767.0, 0.0, 32867.5, 50.3);
        }

        let transform = snapped_transform(
            &state,
            shape_id,
            Matrix::translate((0.35, 0.0)),
            PixelPrecision::Both,
        );

        assert!(transform.is_translate(), "a move became {:?}", transform);
        assert_eq!(transform.translate_x(), 0.0);
        assert_eq!(transform.translate_y(), 0.0);
    }

    #[test]
    fn test_propagate_pixel_precision_board_child_gets_exact_move() {
        let board_id = Uuid::new_v4();
        let child_id = Uuid::new_v4();
        let mut state = State::new();
        state.shapes.initialize(10);
        {
            let child = state.shapes.add_shape(child_id);
            child.set_selrect(256.0, 33512.0, 356.0, 33562.0);

            let board = state.shapes.add_shape(board_id);
            board.set_shape_type(Type::Frame(Frame::default()));
            board.add_child(child_id);
            board.set_selrect(0.0, 33500.0, 600.0, 33700.0);
        }

        let entries = [TransformEntry::from_input(
            board_id,
            Matrix::translate((-14.6, 0.3)),
        )];
        let result = propagate_modifiers(&state, &entries, PixelPrecision::Both).unwrap();
        let find = |id: Uuid| {
            result
                .iter()
                .find(|entry| entry.id == id)
                .map(|entry| entry.transform)
                .unwrap()
        };

        let board_transform = find(board_id);
        let child_transform = find(child_id);

        assert_eq!(child_transform, board_transform);
        assert_eq!(child_transform.translate_x(), -15.0);
        assert_eq!(child_transform.translate_y(), 0.0);
    }

    #[test]
    fn test_propagate_pixel_precision_near_move_with_tiny_scale_lands_on_grid() {
        let shape_id = Uuid::new_v4();
        let mut state = State::new();
        state.shapes.initialize(10);
        {
            let shape = state.shapes.add_shape(shape_id);
            shape.set_selrect(2500.0, 0.0, 2501.0, 10.0);
        }

        let mut entry = Matrix::translate((-1000.0, 0.0));
        entry.post_scale((1.0003, 1.0), None);
        entry.post_translate(Point::new(1000.0, 0.0));

        let transform = snapped_transform(&state, shape_id, entry, PixelPrecision::Both);
        let bounds = state
            .shapes
            .get(&shape_id)
            .unwrap()
            .bounds()
            .transform(&transform);

        assert!(
            is_close_to(bounds.min_x(), bounds.min_x().round()),
            "shape landed off the pixel grid at x = {}",
            bounds.min_x()
        );
    }

    #[test]
    fn test_propagate_pixel_precision_resize_only_rounds_the_changed_dimension() {
        let shape_id = Uuid::new_v4();
        let mut state = State::new();
        state.shapes.initialize(10);
        {
            let shape = state.shapes.add_shape(shape_id);
            shape.set_selrect(10.4, 20.6, 110.9, 70.9);
        }

        // Drag the right edge: the width lands on the grid, the height and
        // the top-left corner stay put.
        let mut resize = Matrix::scale((103.3 / 100.5, 1.0));
        resize.post_translate(Point::new(10.4, 20.6));
        resize.pre_translate(Point::new(-10.4, -20.6));

        let entry = TransformEntry::from_input(shape_id, resize);
        let result = propagate_modifiers(&state, &[entry], PixelPrecision::Both).unwrap();

        let transform = result
            .iter()
            .find(|entry| entry.id == shape_id)
            .map(|entry| entry.transform)
            .unwrap();

        let bounds = state
            .shapes
            .get_raw(&shape_id)
            .unwrap()
            .bounds()
            .transform(&transform);

        assert!(is_close_to(bounds.width(), 103.0));
        assert!(is_close_to(bounds.height(), 50.3));
        assert!(is_close_to(bounds.min_x(), 10.4));
        assert!(is_close_to(bounds.min_y(), 20.6));
    }

    #[test]
    fn test_group_bounds() {
        let parent_id = Uuid::new_v4();
        let shapes = {
            let mut shapes = ShapesPool::new();
            shapes.initialize(10);

            let child1_id = Uuid::new_v4();
            let child1 = shapes.add_shape(child1_id);
            child1.set_selrect(3.0, 3.0, 2.0, 2.0);

            let child2_id = Uuid::new_v4();
            let child2 = shapes.add_shape(child2_id);
            child2.set_selrect(0.0, 0.0, 1.0, 1.0);

            let parent = shapes.add_shape(parent_id);
            parent.set_shape_type(Type::Group(Group::default()));
            parent.add_child(child1_id);
            parent.add_child(child2_id);
            parent.set_selrect(0.0, 0.0, 3.0, 3.0);
            shapes
        };

        let parent = shapes.get(&parent_id).unwrap();

        let bounds = calculate_group_bounds(parent, &shapes, &FxHashMap::default()).unwrap();

        assert_eq!(bounds.width(), 3.0);
        assert_eq!(bounds.height(), 3.0);
    }

    #[test]
    fn test_turned_bool_bounds_keep_its_orientation() {
        let bool_id = Uuid::new_v4();
        let child_id = Uuid::new_v4();
        let shapes = {
            let mut shapes = ShapesPool::new();
            shapes.initialize(10);

            let child = shapes.add_shape(child_id);
            child.set_selrect(0.0, 0.0, 50.0, 50.0);

            let parent = shapes.add_shape(bool_id);
            parent.set_shape_type(Type::Bool(Bool::default()));
            parent.add_child(child_id);
            parent.set_selrect(0.0, 0.0, 50.0, 50.0);
            shapes
        };

        // the bool and its child turned 45 degrees about their center
        let mut turn = Matrix::rotate_deg(45.0);
        turn.pre_translate(Point::new(-25.0, -25.0));
        turn.post_translate(Point::new(25.0, 25.0));
        let parent = shapes.get(&bool_id).unwrap();
        let mut bounds = FxHashMap::default();
        bounds.insert(bool_id, parent.bounds().transform(&turn));
        let mut modifiers = FxHashMap::default();
        modifiers.insert(child_id, turn);

        let result = calculate_bool_bounds(parent, &shapes, &bounds, &modifiers).unwrap();

        assert!((result.width() - 50.0).abs() < 0.01, "{}", result.width());
        assert!((result.height() - 50.0).abs() < 0.01, "{}", result.height());
        let center = result.center();
        assert!((center.x - 25.0).abs() < 0.01 && (center.y - 25.0).abs() < 0.01);
    }

    #[test]
    fn test_masked_group_bounds_are_mask_bounds() {
        let parent_id = Uuid::new_v4();
        let shapes = {
            let mut shapes = ShapesPool::new();
            shapes.initialize(10);

            let mask_id = Uuid::new_v4();
            let mask = shapes.add_shape(mask_id);
            mask.set_selrect(1.0, 1.0, 5.0, 5.0);

            let content_id = Uuid::new_v4();
            let content = shapes.add_shape(content_id);
            content.set_selrect(0.0, 0.0, 10.0, 10.0);

            let parent = shapes.add_shape(parent_id);
            parent.set_shape_type(Type::Group(Group { masked: true }));
            parent.add_child(mask_id);
            parent.add_child(content_id);
            parent.set_selrect(1.0, 1.0, 5.0, 5.0);
            shapes
        };

        let parent = shapes.get(&parent_id).unwrap();

        let bounds = calculate_masked_group_bounds(parent, &shapes, &FxHashMap::default()).unwrap();

        assert_eq!(bounds.width(), 4.0);
        assert_eq!(bounds.height(), 4.0);
    }

    fn add_flex_row(shape: &mut Shape) {
        shape.set_shape_type(Type::Frame(Frame::default()));
        shape.set_flex_layout_data(
            FlexDirection::Row,
            0.0,
            0.0,
            AlignItems::Start,
            AlignContent::Start,
            JustifyItems::Start,
            JustifyContent::Start,
            WrapType::NoWrap,
            0.0,
            0.0,
            0.0,
            0.0,
        );
    }

    fn add_fixed_layout_child(shape: &mut Shape, parent_id: Uuid) {
        shape.set_parent(parent_id);
        shape.set_flex_layout_child_data(
            0.0,
            0.0,
            0.0,
            0.0,
            Sizing::Fix,
            Sizing::Fix,
            None,
            None,
            None,
            None,
            None,
            false,
            None,
        );
    }

    #[test]
    fn test_reflow_lays_out_nested_layout_that_keeps_its_size() {
        let outer_id = Uuid::new_v4();
        let inner_id = Uuid::new_v4();
        let child_id = Uuid::new_v4();

        let mut state = State::new();
        state.shapes.initialize(10);
        {
            let child = state.shapes.add_shape(child_id);
            child.set_selrect(100.0, 0.0, 116.0, 16.0);
            add_fixed_layout_child(child, inner_id);

            let inner = state.shapes.add_shape(inner_id);
            add_flex_row(inner);
            add_fixed_layout_child(inner, outer_id);
            inner.add_child(child_id);
            inner.set_selrect(0.0, 0.0, 300.0, 16.0);

            let outer = state.shapes.add_shape(outer_id);
            add_flex_row(outer);
            outer.add_child(inner_id);
            outer.set_selrect(0.0, 0.0, 300.0, 16.0);
        }

        let entry = TransformEntry::from_input(outer_id, Matrix::new_identity());
        let result = propagate_modifiers(&state, &[entry], PixelPrecision::Disabled).unwrap();

        let transform = result
            .iter()
            .find(|entry| entry.id == child_id)
            .map(|entry| entry.transform)
            .expect("the child of the nested layout is laid out");

        let child = state.shapes.get(&child_id).unwrap();
        let bounds = child.bounds().transform(&transform);

        assert!(is_close_to(bounds.min_x(), 0.0));
    }

    #[derive(Clone, Copy)]
    enum TestLayout {
        None,
        Flex,
        Grid,
    }

    #[derive(Clone, Copy, PartialEq)]
    enum Child {
        InFlow,
        Absolute,
        Hidden,
    }

    /// Adds a shape with no gaps or padding: auto-sized at the root, fixed below.
    fn add_shape(
        state: &mut State,
        parent: Option<Uuid>,
        (left, top, right, bottom): (f32, f32, f32, f32),
        layout: TestLayout,
    ) -> Uuid {
        let id = Uuid::new_v4();
        let sizing = if parent.is_some() {
            Sizing::Fix
        } else {
            Sizing::Auto
        };
        let shape = state.shapes.add_shape(id);
        if !matches!(layout, TestLayout::None) {
            shape.set_shape_type(Type::Frame(Frame::default()));
        }
        let (align, justify) = (AlignItems::Start, JustifyContent::Start);
        let (content, items) = (AlignContent::Start, JustifyItems::Start);
        match layout {
            TestLayout::Flex => shape.set_flex_layout_data(
                FlexDirection::Row,
                0.0,
                0.0,
                align,
                content,
                items,
                justify,
                WrapType::NoWrap,
                0.0,
                0.0,
                0.0,
                0.0,
            ),
            TestLayout::Grid => shape.set_grid_layout_data(
                GridDirection::Row,
                0.0,
                0.0,
                align,
                content,
                items,
                justify,
                0.0,
                0.0,
                0.0,
                0.0,
            ),
            TestLayout::None => {}
        }
        shape.set_selrect(left, top, right, bottom);
        shape.set_flex_layout_child_data(
            0.0, 0.0, 0.0, 0.0, sizing, sizing, None, None, None, None, None, false, None,
        );
        if let Some(parent) = parent {
            shape.set_parent(parent);
            state.shapes.get_mut(&parent).unwrap().add_child(id);
        }
        id
    }

    fn shape_mut(state: &mut State, id: Uuid) -> &mut Shape {
        state.shapes.get_mut(&id).unwrap()
    }

    fn set_absolute(state: &mut State, id: Uuid) {
        shape_mut(state, id)
            .layout_item
            .as_mut()
            .unwrap()
            .is_absolute = true;
    }

    fn rotate(state: &mut State, id: Uuid, degrees: f32) {
        let (sin, cos) = degrees.to_radians().sin_cos();
        let shape = shape_mut(state, id);
        shape.set_rotation(degrees);
        shape.set_transform(cos, sin, -sin, cos, 0.0, 0.0);
    }

    /// Reflows every layout above `id`, as a committed text resize does.
    fn reflow(state: &State, id: Uuid) -> Vec<TransformEntry> {
        let entry = TransformEntry::from_input(id, Matrix::default());
        propagate_modifiers(state, &[entry], PixelPrecision::Disabled).unwrap()
    }

    fn size_after(state: &State, result: &[TransformEntry], id: Uuid) -> (f32, f32) {
        let mut bounds = state.shapes.get_raw(&id).unwrap().bounds();
        if let Some(entry) = result.iter().find(|e| e.id == id) {
            bounds = bounds.transform(&entry.transform);
        }
        (bounds.width(), bounds.height())
    }

    fn assert_size((width, height): (f32, f32), (expected_w, expected_h): (f32, f32)) {
        assert!(
            is_close_to(width, expected_w) && is_close_to(height, expected_h),
            "got {width}x{height}, expected {expected_w}x{expected_h}"
        );
    }

    #[test]
    fn test_rotated_shape_under_absolute_child_of_auto_flex_does_not_collapse() {
        // Tree from #12763: auto flex > absolute frame > rotated flex row > leaf.
        for absolute_layout in [TestLayout::Flex, TestLayout::Grid] {
            let mut state = State::new();
            state.shapes.initialize(10);
            let root = (-1545.0, -72.0, 232.0, 824.0);
            let auto = add_shape(&mut state, None, root, TestLayout::Flex);
            let frame = (-1399.0, 9.0, 72.75, 763.0);
            let absolute = add_shape(&mut state, Some(auto), frame, absolute_layout);
            set_absolute(&mut state, absolute);
            let row = (-1379.0, 29.0, -1043.0, 83.0);
            let row = add_shape(&mut state, Some(absolute), row, TestLayout::Flex);
            let leaf = (-1365.0, 47.0, -1335.0, 64.0);
            let leaf = add_shape(&mut state, Some(row), leaf, TestLayout::None);
            rotate(&mut state, row, 0.0915);
            rotate(&mut state, leaf, 0.0915);

            let result = reflow(&state, leaf);

            for entry in &result {
                let (width, height) = size_after(&state, &result, entry.id);
                assert!(width > 1.0 && height > 1.0, "{} collapsed", entry.id);
            }
        }
    }

    #[test]
    fn test_collapsing_a_rotated_frame_is_a_recoverable_error() {
        let mut state = State::new();
        state.shapes.initialize(10);
        let frame = (0.0, 0.0, 300.0, 100.0);
        let frame = add_shape(&mut state, None, frame, TestLayout::Flex);
        let child = add_shape(
            &mut state,
            Some(frame),
            (10.0, 10.0, 50.0, 50.0),
            TestLayout::None,
        );
        set_absolute(&mut state, child);
        rotate(&mut state, frame, 0.0915);

        // Squash the frame to zero width: its rotated corners end on one line.
        let entry = TransformEntry::from_input(frame, Matrix::scale((0.0, 1.0)));
        let result = propagate_modifiers(&state, &[entry], PixelPrecision::Disabled);

        assert!(matches!(
            result,
            Err(crate::error::Error::RecoverableError(_))
        ));
    }

    /// An auto-size frame with one 100x50 child. Grids get two fixed 100px
    /// columns and one fixed 50px row.
    fn add_auto_frame(
        layout: TestLayout,
        child: Child,
        frame_rect: (f32, f32, f32, f32),
    ) -> (State, Uuid) {
        let mut state = State::new();
        state.shapes.initialize(10);
        let frame = add_shape(&mut state, None, frame_rect, layout);
        let rect = (10.0, 10.0, 110.0, 60.0);
        let child_id = add_shape(&mut state, Some(frame), rect, TestLayout::None);
        match child {
            Child::Absolute => set_absolute(&mut state, child_id),
            Child::Hidden => shape_mut(&mut state, child_id).set_hidden(true),
            Child::InFlow => {}
        }
        if matches!(layout, TestLayout::Grid) {
            let column = GridTrack {
                track_type: GridTrackType::Fixed,
                value: 100.0,
            };
            let row = GridTrack {
                track_type: GridTrackType::Fixed,
                value: 50.0,
            };
            let shape = shape_mut(&mut state, frame);
            shape.set_grid_columns(vec![column.clone(), column]);
            shape.set_grid_rows(vec![row]);
            if child != Child::Absolute {
                shape.set_grid_cells(vec![GridCell {
                    row: 1,
                    row_span: 1,
                    column: 1,
                    column_span: 1,
                    align_self: None,
                    justify_self: None,
                    shape: Some(child_id),
                }]);
            }
        }
        (state, frame)
    }

    /// Size of an auto-size 500x300 frame with one 100x50 child, after reflow.
    fn auto_frame_size(layout: TestLayout, child: Child) -> (f32, f32) {
        let (state, frame) = add_auto_frame(layout, child, (0.0, 0.0, 500.0, 300.0));
        let result = reflow(&state, frame);
        size_after(&state, &result, frame)
    }

    #[test]
    fn test_auto_flex_size_by_child_kind() {
        use Child::*;
        assert_size(auto_frame_size(TestLayout::Flex, InFlow), (100.0, 50.0));
        assert_size(auto_frame_size(TestLayout::Flex, Absolute), (500.0, 300.0));
        // Known difference from CLJS, which sizes the frame to hidden children.
        assert_size(auto_frame_size(TestLayout::Flex, Hidden), (500.0, 300.0));
    }

    #[test]
    fn test_auto_grid_size_by_child_kind() {
        use Child::*;
        assert_size(auto_frame_size(TestLayout::Grid, InFlow), (200.0, 50.0));
        assert_size(auto_frame_size(TestLayout::Grid, Absolute), (500.0, 300.0));
        // Grid takes its size from its tracks; hidden children still count.
        assert_size(auto_frame_size(TestLayout::Grid, Hidden), (200.0, 50.0));
    }

    // ---- Minimum and maximum sizes of a board sized by its content

    /// `(x, y, width, height)`
    type Xywh = (f32, f32, f32, f32);

    #[derive(Clone, Copy, Default)]
    struct SizeLimits {
        min_w: Option<f32>,
        max_w: Option<f32>,
        min_h: Option<f32>,
        max_h: Option<f32>,
    }

    const NO_LIMITS: SizeLimits = SizeLimits {
        min_w: None,
        max_w: None,
        min_h: None,
        max_h: None,
    };

    fn set_size_limits(state: &mut State, id: Uuid, limits: SizeLimits) {
        let item = shape_mut(state, id).layout_item.as_mut().unwrap();
        item.min_w = limits.min_w;
        item.max_w = limits.max_w;
        item.min_h = limits.min_h;
        item.max_h = limits.max_h;
    }

    fn set_flex(
        state: &mut State,
        id: Uuid,
        direction: FlexDirection,
        wrap_type: WrapType,
        align_items: AlignItems,
        justify_content: JustifyContent,
    ) {
        shape_mut(state, id).set_flex_layout_data(
            direction,
            0.0,
            0.0,
            align_items,
            AlignContent::Start,
            JustifyItems::Start,
            justify_content,
            wrap_type,
            0.0,
            0.0,
            0.0,
            0.0,
        );
    }

    /// A grid with one track of `track` on each axis and a single cell holding `child`.
    fn set_single_cell_grid(
        state: &mut State,
        id: Uuid,
        track: GridTrack,
        child: Uuid,
        (align_items, align_content): (AlignItems, AlignContent),
        (justify_items, justify_content): (JustifyItems, JustifyContent),
    ) {
        let shape = shape_mut(state, id);
        shape.set_grid_layout_data(
            GridDirection::Row,
            0.0,
            0.0,
            align_items,
            align_content,
            justify_items,
            justify_content,
            0.0,
            0.0,
            0.0,
            0.0,
        );
        shape.set_grid_columns(vec![track.clone()]);
        shape.set_grid_rows(vec![track]);
        shape.set_grid_cells(vec![GridCell {
            row: 1,
            row_span: 1,
            column: 1,
            column_span: 1,
            align_self: None,
            justify_self: None,
            shape: Some(child),
        }]);
    }

    /// The bounds `(x, y, width, height)` of `id` after the reflow.
    fn bounds_after(state: &State, result: &[TransformEntry], id: Uuid) -> Xywh {
        let mut bounds = state.shapes.get_raw(&id).unwrap().bounds();
        if let Some(entry) = result.iter().find(|e| e.id == id) {
            bounds = bounds.transform(&entry.transform);
        }
        (
            bounds.min_x(),
            bounds.min_y(),
            bounds.width(),
            bounds.height(),
        )
    }

    fn assert_bounds(actual: Xywh, expected: Xywh, what: &str) {
        let (x, y, w, h) = actual;
        let (ex, ey, ew, eh) = expected;
        assert!(
            is_close_to(x, ex) && is_close_to(y, ey) && is_close_to(w, ew) && is_close_to(h, eh),
            "{what}: got ({x}, {y}) {w}x{h}, expected ({ex}, {ey}) {ew}x{eh}"
        );
    }

    /// Bounds of a 500x300 flex board sized by its content and of its 100x50 child, after reflow.
    fn auto_flex_bounds(
        direction: FlexDirection,
        alignment: (AlignItems, JustifyContent),
        limits: SizeLimits,
    ) -> (Xywh, Xywh) {
        let mut state = State::new();
        state.shapes.initialize(10);
        let board = add_shape(&mut state, None, (0.0, 0.0, 500.0, 300.0), TestLayout::Flex);
        let rect = (10.0, 10.0, 110.0, 60.0);
        let child = add_shape(&mut state, Some(board), rect, TestLayout::None);
        let (align_items, justify_content) = alignment;
        set_flex(
            &mut state,
            board,
            direction,
            WrapType::NoWrap,
            align_items,
            justify_content,
        );
        set_size_limits(&mut state, board, limits);

        let result = reflow(&state, board);
        (
            bounds_after(&state, &result, board),
            bounds_after(&state, &result, child),
        )
    }

    const START: (AlignItems, JustifyContent) = (AlignItems::Start, JustifyContent::Start);
    const CENTER: (AlignItems, JustifyContent) = (AlignItems::Center, JustifyContent::Center);
    const END: (AlignItems, JustifyContent) = (AlignItems::End, JustifyContent::End);

    #[test]
    fn test_auto_flex_board_keeps_its_min_and_max_sizes() {
        for direction in [FlexDirection::Row, FlexDirection::Column] {
            let size = |limits| auto_flex_bounds(direction, START, limits).0;

            assert_bounds(size(NO_LIMITS), (0.0, 0.0, 100.0, 50.0), "content");

            let min = SizeLimits {
                min_w: Some(200.0),
                min_h: Some(120.0),
                ..NO_LIMITS
            };
            assert_bounds(size(min), (0.0, 0.0, 200.0, 120.0), "minimum");

            let max = SizeLimits {
                max_w: Some(60.0),
                max_h: Some(30.0),
                ..NO_LIMITS
            };
            assert_bounds(size(max), (0.0, 0.0, 60.0, 30.0), "maximum");

            // Limits the content already respects change nothing
            let loose = SizeLimits {
                min_w: Some(10.0),
                max_w: Some(400.0),
                min_h: Some(10.0),
                max_h: Some(400.0),
            };
            assert_bounds(size(loose), (0.0, 0.0, 100.0, 50.0), "loose limits");
        }
    }

    #[test]
    fn test_auto_flex_board_minimum_wins_over_a_smaller_maximum() {
        // As in CSS, where `min-width: 200px; max-width: 60px` gives 200px
        let conflicting = SizeLimits {
            min_w: Some(200.0),
            max_w: Some(60.0),
            min_h: Some(120.0),
            max_h: Some(30.0),
        };
        for direction in [FlexDirection::Row, FlexDirection::Column] {
            let (board, _) = auto_flex_bounds(direction, START, conflicting);
            assert_bounds(board, (0.0, 0.0, 200.0, 120.0), "conflicting limits");
        }
    }

    #[test]
    fn test_auto_flex_board_keeps_the_minimum_size_under_a_zero_maximum() {
        let zero = SizeLimits {
            max_w: Some(0.0),
            ..NO_LIMITS
        };
        for direction in [FlexDirection::Row, FlexDirection::Column] {
            let (board, _) = auto_flex_bounds(direction, START, zero);
            assert_bounds(board, (0.0, 0.0, 0.01, 50.0), "zero maximum");
        }
    }

    #[test]
    fn test_auto_flex_board_aligns_children_in_its_constrained_size() {
        let min = SizeLimits {
            min_w: Some(200.0),
            min_h: Some(120.0),
            ..NO_LIMITS
        };
        let max = SizeLimits {
            max_w: Some(60.0),
            max_h: Some(30.0),
            ..NO_LIMITS
        };
        for direction in [FlexDirection::Row, FlexDirection::Column] {
            let child = |alignment, limits| auto_flex_bounds(direction, alignment, limits).1;

            assert_bounds(
                child(START, min),
                (0.0, 0.0, 100.0, 50.0),
                "start in minimum",
            );
            assert_bounds(
                child(CENTER, min),
                (50.0, 35.0, 100.0, 50.0),
                "center in minimum",
            );
            assert_bounds(
                child(END, min),
                (100.0, 70.0, 100.0, 50.0),
                "end in minimum",
            );
            assert_bounds(
                child(CENTER, max),
                (-20.0, -10.0, 100.0, 50.0),
                "center in maximum",
            );
        }
    }

    /// Bounds of a wrapping flex board sized by its content and of its two children, after
    /// reflow: 80x20 children in a row, 20x80 ones in a column.
    fn auto_wrap_bounds(direction: FlexDirection, limits: SizeLimits) -> (Xywh, Vec<Xywh>) {
        let mut state = State::new();
        state.shapes.initialize(10);
        let board = add_shape(&mut state, None, (0.0, 0.0, 500.0, 300.0), TestLayout::Flex);
        let (w, h) = if matches!(direction, FlexDirection::Row) {
            (80.0, 20.0)
        } else {
            (20.0, 80.0)
        };
        let children: Vec<Uuid> = (0..2)
            .map(|_| add_shape(&mut state, Some(board), (0.0, 0.0, w, h), TestLayout::None))
            .collect();
        set_flex(
            &mut state,
            board,
            direction,
            WrapType::Wrap,
            AlignItems::Start,
            JustifyContent::Start,
        );
        set_size_limits(&mut state, board, limits);

        let result = reflow(&state, board);
        let mut children: Vec<_> = children
            .iter()
            .map(|id| bounds_after(&state, &result, *id))
            .collect();
        children.sort_by(|a, b| (a.0, a.1).partial_cmp(&(b.0, b.1)).unwrap());
        (bounds_after(&state, &result, board), children)
    }

    #[test]
    fn test_auto_flex_board_wraps_in_its_maximum_main_size() {
        let row_max = SizeLimits {
            max_w: Some(100.0),
            ..NO_LIMITS
        };
        let (board, children) = auto_wrap_bounds(FlexDirection::Row, row_max);
        assert_bounds(board, (0.0, 0.0, 100.0, 40.0), "row board");
        assert_bounds(children[0], (0.0, 0.0, 80.0, 20.0), "row first child");
        assert_bounds(children[1], (0.0, 20.0, 80.0, 20.0), "row second child");

        let column_max = SizeLimits {
            max_h: Some(100.0),
            ..NO_LIMITS
        };
        let (board, children) = auto_wrap_bounds(FlexDirection::Column, column_max);
        assert_bounds(board, (0.0, 0.0, 40.0, 100.0), "column board");
        assert_bounds(children[0], (0.0, 0.0, 20.0, 80.0), "column first child");
        assert_bounds(children[1], (20.0, 0.0, 20.0, 80.0), "column second child");

        // Without a maximum, the children stay on one track
        let (board, _) = auto_wrap_bounds(FlexDirection::Row, NO_LIMITS);
        assert_bounds(board, (0.0, 0.0, 160.0, 20.0), "row board without maximum");
    }

    #[test]
    fn test_auto_flex_board_across_size_after_wrapping_keeps_its_limits() {
        // The two tracks need 40, the across size is then limited
        let max = SizeLimits {
            max_w: Some(100.0),
            max_h: Some(30.0),
            ..NO_LIMITS
        };
        let (board, _) = auto_wrap_bounds(FlexDirection::Row, max);
        assert_bounds(board, (0.0, 0.0, 100.0, 30.0), "maximum across size");

        let min = SizeLimits {
            max_w: Some(100.0),
            min_h: Some(60.0),
            ..NO_LIMITS
        };
        let (board, children) = auto_wrap_bounds(FlexDirection::Row, min);
        assert_bounds(board, (0.0, 0.0, 100.0, 60.0), "minimum across size");
        assert_bounds(children[1], (0.0, 20.0, 80.0, 20.0), "second track");

        // A minimum below the size of the tracks keeps it
        let row_min = SizeLimits {
            max_w: Some(100.0),
            min_h: Some(30.0),
            ..NO_LIMITS
        };
        let (board, children) = auto_wrap_bounds(FlexDirection::Row, row_min);
        assert_bounds(
            board,
            (0.0, 0.0, 100.0, 40.0),
            "row minimum below the tracks",
        );
        assert_bounds(children[1], (0.0, 20.0, 80.0, 20.0), "row second track");

        let column_min = SizeLimits {
            max_h: Some(100.0),
            min_w: Some(30.0),
            ..NO_LIMITS
        };
        let (board, children) = auto_wrap_bounds(FlexDirection::Column, column_min);
        assert_bounds(
            board,
            (0.0, 0.0, 40.0, 100.0),
            "column minimum below the tracks",
        );
        assert_bounds(children[1], (20.0, 0.0, 20.0, 80.0), "column second track");
    }

    #[test]
    fn test_auto_flex_child_board_keeps_conflicting_limits_like_css() {
        // A board inside a layout gets `min-height` and `max-height` in the generated CSS,
        // where the minimum wins
        let mut state = State::new();
        state.shapes.initialize(10);
        let parent = add_shape(&mut state, None, (0.0, 0.0, 500.0, 300.0), TestLayout::Flex);
        let board = add_shape(
            &mut state,
            Some(parent),
            (0.0, 0.0, 100.0, 50.0),
            TestLayout::Flex,
        );
        add_shape(
            &mut state,
            Some(board),
            (0.0, 0.0, 100.0, 50.0),
            TestLayout::None,
        );
        {
            let item = shape_mut(&mut state, board).layout_item.as_mut().unwrap();
            item.h_sizing = Sizing::Auto;
            item.v_sizing = Sizing::Auto;
        }
        let conflicting = SizeLimits {
            min_w: Some(200.0),
            max_w: Some(60.0),
            min_h: Some(80.0),
            max_h: Some(30.0),
        };
        set_size_limits(&mut state, board, conflicting);

        let result = reflow(&state, board);
        assert_bounds(
            bounds_after(&state, &result, board),
            (0.0, 0.0, 200.0, 80.0),
            "board",
        );
        assert_bounds(
            bounds_after(&state, &result, parent),
            (0.0, 0.0, 200.0, 80.0),
            "parent sized by the board",
        );
    }

    #[test]
    fn test_auto_flex_board_wraps_an_oversized_first_child_without_an_empty_track() {
        // The maximum makes the main size smaller than the only child: no empty track
        // (and no gap) before it
        for direction in [FlexDirection::Row, FlexDirection::Column] {
            let is_row = matches!(direction, FlexDirection::Row);
            let mut state = State::new();
            state.shapes.initialize(10);
            let board = add_shape(&mut state, None, (0.0, 0.0, 500.0, 300.0), TestLayout::Flex);
            let (w, h) = if is_row { (120.0, 20.0) } else { (20.0, 120.0) };
            let child = add_shape(&mut state, Some(board), (0.0, 0.0, w, h), TestLayout::None);
            shape_mut(&mut state, board).set_flex_layout_data(
                direction,
                10.0,
                10.0,
                AlignItems::Start,
                AlignContent::Start,
                JustifyItems::Start,
                JustifyContent::Start,
                WrapType::Wrap,
                0.0,
                0.0,
                0.0,
                0.0,
            );
            let limits = if is_row {
                SizeLimits {
                    max_w: Some(100.0),
                    ..NO_LIMITS
                }
            } else {
                SizeLimits {
                    max_h: Some(100.0),
                    ..NO_LIMITS
                }
            };
            set_size_limits(&mut state, board, limits);

            let result = reflow(&state, board);
            let expected_board = if is_row {
                (0.0, 0.0, 100.0, 20.0)
            } else {
                (0.0, 0.0, 20.0, 100.0)
            };
            assert_bounds(
                bounds_after(&state, &result, board),
                expected_board,
                "board",
            );
            assert_bounds(
                bounds_after(&state, &result, child),
                (0.0, 0.0, w, h),
                "child",
            );
        }
    }

    /// Bounds of a 50x50 grid board sized by its content, with one `track` on each axis,
    /// and of its 50x50 child, after reflow.
    fn auto_grid_bounds(track: GridTrack, aligned: bool, limits: SizeLimits) -> (Xywh, Xywh) {
        let mut state = State::new();
        state.shapes.initialize(10);
        let board = add_shape(&mut state, None, (0.0, 0.0, 50.0, 50.0), TestLayout::Grid);
        let rect = (0.0, 0.0, 50.0, 50.0);
        let child = add_shape(&mut state, Some(board), rect, TestLayout::None);
        let (align, justify) = if aligned {
            (
                (AlignItems::Center, AlignContent::Center),
                (JustifyItems::Center, JustifyContent::Center),
            )
        } else {
            (
                (AlignItems::Start, AlignContent::Start),
                (JustifyItems::Start, JustifyContent::Start),
            )
        };
        set_single_cell_grid(&mut state, board, track, child, align, justify);
        set_size_limits(&mut state, board, limits);

        let result = reflow(&state, board);
        (
            bounds_after(&state, &result, board),
            bounds_after(&state, &result, child),
        )
    }

    const FIXED_50: GridTrack = GridTrack {
        track_type: GridTrackType::Fixed,
        value: 50.0,
    };
    const ONE_FR: GridTrack = GridTrack {
        track_type: GridTrackType::Flex,
        value: 1.0,
    };

    /// Bounds of a 100x100 grid board sized by its content, with a 50px track on the
    /// constrained axis, a 50% track on the other one, and a 30x30 child in the cell,
    /// after reflow. `is_column`: the 50% track is a column instead of a row.
    fn auto_grid_percent_bounds(is_column: bool, limits: SizeLimits) -> (Xywh, Xywh) {
        let mut state = State::new();
        state.shapes.initialize(10);
        let board = add_shape(&mut state, None, (0.0, 0.0, 100.0, 100.0), TestLayout::Grid);
        let child = add_shape(
            &mut state,
            Some(board),
            (0.0, 0.0, 30.0, 30.0),
            TestLayout::None,
        );
        let percent = GridTrack {
            track_type: GridTrackType::Percent,
            value: 50.0,
        };
        let (columns, rows) = if is_column {
            (percent, FIXED_50)
        } else {
            (FIXED_50, percent)
        };
        let shape = shape_mut(&mut state, board);
        shape.set_grid_columns(vec![columns]);
        shape.set_grid_rows(vec![rows]);
        shape.set_grid_cells(vec![GridCell {
            row: 1,
            row_span: 1,
            column: 1,
            column_span: 1,
            align_self: None,
            justify_self: None,
            shape: Some(child),
        }]);
        set_size_limits(&mut state, board, limits);

        let result = reflow(&state, board);
        (
            bounds_after(&state, &result, board),
            bounds_after(&state, &result, child),
        )
    }

    #[test]
    fn test_auto_grid_board_keeps_the_tracks_of_its_unconstrained_axis() {
        // The 50% row of a board that hugs its height is sized by its content, 30: the
        // second pass, for the minimum width, keeps that row
        let min_w = SizeLimits {
            min_w: Some(200.0),
            ..NO_LIMITS
        };
        let (board, child) = auto_grid_percent_bounds(false, min_w);
        assert_bounds(board, (0.0, 0.0, 200.0, 30.0), "board, percent row");
        assert_bounds(child, (0.0, 0.0, 30.0, 30.0), "child in the percent row");

        // The same row as without limits
        let (board, child) = auto_grid_percent_bounds(false, NO_LIMITS);
        assert_bounds(
            board,
            (0.0, 0.0, 50.0, 30.0),
            "board, percent row, no limits",
        );
        assert_bounds(
            child,
            (0.0, 0.0, 30.0, 30.0),
            "child in the percent row, no limits",
        );

        let min_h = SizeLimits {
            min_h: Some(200.0),
            ..NO_LIMITS
        };
        let (board, child) = auto_grid_percent_bounds(true, min_h);
        assert_bounds(board, (0.0, 0.0, 30.0, 200.0), "board, percent column");
        assert_bounds(child, (0.0, 0.0, 30.0, 30.0), "child in the percent column");
    }

    #[test]
    fn test_auto_grid_board_keeps_its_min_and_max_sizes() {
        let size = |limits| auto_grid_bounds(FIXED_50, false, limits).0;

        assert_bounds(size(NO_LIMITS), (0.0, 0.0, 50.0, 50.0), "content");

        let min = SizeLimits {
            min_w: Some(200.0),
            min_h: Some(120.0),
            ..NO_LIMITS
        };
        assert_bounds(size(min), (0.0, 0.0, 200.0, 120.0), "minimum");

        let max = SizeLimits {
            max_w: Some(30.0),
            max_h: Some(20.0),
            ..NO_LIMITS
        };
        assert_bounds(size(max), (0.0, 0.0, 30.0, 20.0), "maximum");

        let conflicting = SizeLimits {
            min_w: Some(200.0),
            max_w: Some(30.0),
            min_h: Some(120.0),
            max_h: Some(20.0),
        };
        assert_bounds(size(conflicting), (0.0, 0.0, 200.0, 120.0), "conflicting");
    }

    #[test]
    fn test_auto_grid_board_keeps_the_minimum_size_under_a_zero_maximum() {
        let zero = SizeLimits {
            max_w: Some(0.0),
            ..NO_LIMITS
        };
        let (board, _) = auto_grid_bounds(FIXED_50, false, zero);
        assert_bounds(board, (0.0, 0.0, 0.01, 50.0), "zero maximum");
    }

    #[test]
    fn test_auto_grid_board_places_tracks_in_its_constrained_size() {
        let min = SizeLimits {
            min_w: Some(200.0),
            min_h: Some(120.0),
            ..NO_LIMITS
        };

        // Centered 50px tracks: the child is centered in the minimum size
        let (_, child) = auto_grid_bounds(FIXED_50, true, min);
        assert_bounds(child, (75.0, 35.0, 50.0, 50.0), "centered fixed tracks");

        // Start tracks stay at the start
        let (_, child) = auto_grid_bounds(FIXED_50, false, min);
        assert_bounds(child, (0.0, 0.0, 50.0, 50.0), "start fixed tracks");

        // A 1fr track takes the whole minimum size, the child is centered in its cell
        let (board, child) = auto_grid_bounds(ONE_FR, true, min);
        assert_bounds(board, (0.0, 0.0, 200.0, 120.0), "board with 1fr tracks");
        assert_bounds(child, (75.0, 35.0, 50.0, 50.0), "child in 1fr tracks");

        // Without limits, the 1fr track keeps the size of its content
        let (board, child) = auto_grid_bounds(ONE_FR, true, NO_LIMITS);
        assert_bounds(
            board,
            (0.0, 0.0, 50.0, 50.0),
            "board with 1fr tracks, no limits",
        );
        assert_bounds(
            child,
            (0.0, 0.0, 50.0, 50.0),
            "child in 1fr tracks, no limits",
        );
    }

    /// Reflows an auto-size frame flattened to `frame_rect` and checks that
    /// its transform is finite and grows it to fit its child. CLJS applies
    /// that transform to a flat shape's selrect, which keeps a side of at
    /// least 0.01, so the size is measured on that rect.
    fn assert_flat_auto_frame_grows(
        layout: TestLayout,
        direction: FlexDirection,
        frame_rect: (f32, f32, f32, f32),
        expected: (f32, f32),
    ) {
        let (mut state, frame) = add_auto_frame(layout, Child::InFlow, frame_rect);
        if matches!(layout, TestLayout::Flex) {
            let (align, justify) = (AlignItems::Start, JustifyContent::Start);
            let (content, items) = (AlignContent::Start, JustifyItems::Start);
            shape_mut(&mut state, frame).set_flex_layout_data(
                direction,
                0.0,
                0.0,
                align,
                content,
                items,
                justify,
                WrapType::NoWrap,
                0.0,
                0.0,
                0.0,
                0.0,
            );
        }

        let result = reflow(&state, frame);

        for entry in &result {
            assert!(entry.transform.is_finite(), "{} not finite", entry.id);
        }
        let (left, top, right, bottom) = frame_rect;
        let selrect = math::Rect::from_xywh(
            left,
            top,
            f32::max(0.01, right - left),
            f32::max(0.01, bottom - top),
        );
        let transform = result.iter().find(|e| e.id == frame).unwrap().transform;
        let bounds = Bounds::from_rect(&selrect).transform(&transform);
        assert_size((bounds.width(), bounds.height()), expected);
    }

    #[test]
    fn test_flat_auto_flex_frame_keeps_finite_transforms() {
        let (row, column) = (FlexDirection::Row, FlexDirection::Column);
        let flat_height = (0.0, 0.0, 500.0, 0.0);
        let flat_width = (0.0, 0.0, 0.0, 300.0);
        assert_flat_auto_frame_grows(TestLayout::Flex, row, flat_height, (100.0, 50.0));
        assert_flat_auto_frame_grows(TestLayout::Flex, column, flat_width, (100.0, 50.0));
    }

    #[test]
    fn test_flat_auto_grid_frame_keeps_finite_transforms() {
        let row = FlexDirection::Row;
        let flat_height = (0.0, 0.0, 500.0, 0.0);
        let flat_width = (0.0, 0.0, 0.0, 300.0);
        assert_flat_auto_frame_grows(TestLayout::Grid, row, flat_height, (200.0, 50.0));
        assert_flat_auto_frame_grows(TestLayout::Grid, row, flat_width, (200.0, 50.0));
    }

    /// An absolute child keeps its size when its flat auto-size parent
    /// grows: its constraints see the parent with the size CLJS gives it.
    fn assert_absolute_child_of_flat_frame_keeps_size(
        layout: TestLayout,
        frame_rect: (f32, f32, f32, f32),
    ) {
        let (mut state, frame) = add_auto_frame(layout, Child::InFlow, frame_rect);
        let rect = (0.0, 0.0, 30.0, 20.0);
        let absolute = add_shape(&mut state, Some(frame), rect, TestLayout::None);
        set_absolute(&mut state, absolute);

        let result = reflow(&state, frame);

        assert_size(size_after(&state, &result, absolute), (30.0, 20.0));
    }

    #[test]
    fn test_absolute_child_of_flat_auto_frame_keeps_size() {
        let flat_height = (0.0, 0.0, 500.0, 0.0);
        let flat_width = (0.0, 0.0, 0.0, 300.0);
        for layout in [TestLayout::Flex, TestLayout::Grid] {
            assert_absolute_child_of_flat_frame_keeps_size(layout, flat_height);
            assert_absolute_child_of_flat_frame_keeps_size(layout, flat_width);
        }
    }

    fn add_text_in_layout(
        state: &mut State,
        parent: Uuid,
        grow_type: GrowType,
        (h_sizing, v_sizing): (Sizing, Sizing),
        (left, top, right, bottom): (f32, f32, f32, f32),
    ) -> Uuid {
        let id = Uuid::new_v4();
        let mut content =
            TextContent::new(math::Rect::from_ltrb(left, top, right, bottom), grow_type);
        content.add_paragraph(crate::shapes::text::tests::test_paragraph(&["hello"]));
        let shape = state.shapes.add_shape(id);
        shape.set_shape_type(Type::Text(content));
        shape.set_selrect(left, top, right, bottom);
        shape.set_flex_layout_child_data(
            0.0, 0.0, 0.0, 0.0, h_sizing, v_sizing, None, None, None, None, None, false, None,
        );
        shape.set_parent(parent);
        state.shapes.get_mut(&parent).unwrap().add_child(id);
        id
    }

    fn add_flex_frame(
        state: &mut State,
        direction: FlexDirection,
        (left, top, right, bottom): (f32, f32, f32, f32),
    ) -> Uuid {
        let id = Uuid::new_v4();
        let shape = state.shapes.add_shape(id);
        shape.set_shape_type(Type::Frame(Frame::default()));
        shape.set_flex_layout_data(
            direction,
            0.0,
            0.0,
            AlignItems::Start,
            AlignContent::Start,
            JustifyItems::Start,
            JustifyContent::Start,
            WrapType::NoWrap,
            0.0,
            0.0,
            0.0,
            0.0,
        );
        shape.set_selrect(left, top, right, bottom);
        id
    }

    fn measured_size(state: &State, id: Uuid) -> (f32, f32) {
        let text = state.shapes.get_raw(&id).unwrap().get_text_content();
        (text.width(), text.size.height)
    }

    #[test]
    fn test_auto_width_text_keeps_the_fill_width_of_its_layout() {
        let mut resources = RenderResources::try_new_headless().expect("headless resources");
        let _guard = TestRenderResourcesGuard::install(&mut resources);
        let mut state = State::new();
        state.shapes.initialize(10);
        let row = add_flex_frame(&mut state, FlexDirection::Row, (0.0, 0.0, 300.0, 100.0));
        let text = add_text_in_layout(
            &mut state,
            row,
            GrowType::AutoWidth,
            (Sizing::Fill, Sizing::Fix),
            (0.0, 0.0, 50.0, 20.0),
        );
        let (measured_w, measured_h) = measured_size(&state, text);
        assert!(measured_w < 100.0, "measured width {measured_w}");

        let result = reflow(&state, text);

        // The layout owns the width; the text still owns its height.
        assert_size(size_after(&state, &result, text), (300.0, measured_h));
    }

    #[test]
    fn test_auto_height_text_keeps_the_fill_height_of_its_layout() {
        let mut resources = RenderResources::try_new_headless().expect("headless resources");
        let _guard = TestRenderResourcesGuard::install(&mut resources);
        let mut state = State::new();
        state.shapes.initialize(10);
        let column = add_flex_frame(&mut state, FlexDirection::Column, (0.0, 0.0, 100.0, 300.0));
        let text = add_text_in_layout(
            &mut state,
            column,
            GrowType::AutoHeight,
            (Sizing::Fix, Sizing::Fill),
            (0.0, 0.0, 100.0, 20.0),
        );
        let (_, measured_h) = measured_size(&state, text);
        assert!(measured_h < 100.0, "measured height {measured_h}");

        let result = reflow(&state, text);

        assert_size(size_after(&state, &result, text), (100.0, 300.0));
    }

    #[test]
    fn test_auto_width_text_with_fill_outside_a_layout_keeps_its_measured_width() {
        let mut resources = RenderResources::try_new_headless().expect("headless resources");
        let _guard = TestRenderResourcesGuard::install(&mut resources);
        let mut state = State::new();
        state.shapes.initialize(10);
        // A plain frame: a stale Fill sizing from an old layout does not count.
        let frame = add_shape(&mut state, None, (0.0, 0.0, 300.0, 100.0), TestLayout::None);
        shape_mut(&mut state, frame).set_shape_type(Type::Frame(Frame::default()));
        let text = add_text_in_layout(
            &mut state,
            frame,
            GrowType::AutoWidth,
            (Sizing::Fill, Sizing::Fill),
            (0.0, 0.0, 50.0, 20.0),
        );
        let measured = measured_size(&state, text);

        let entry = TransformEntry::from_input(text, Matrix::scale((4.0, 1.0)));
        let result = propagate_modifiers(&state, &[entry], PixelPrecision::Disabled).unwrap();

        assert_size(size_after(&state, &result, text), measured);
    }

    /// Largest distance any corner of the shape travels under `entry`.
    fn corner_displacement(state: &State, entry: &TransformEntry) -> f32 {
        let before = state.shapes.get_raw(&entry.id).unwrap().bounds();
        let after = before.transform(&entry.transform);
        before
            .points()
            .into_iter()
            .zip(after.points())
            .map(|(a, b)| Point::distance(a, b))
            .fold(0.0, f32::max)
    }

    /// A plain board 38,000 px down with three 200px layout frames, each
    /// holding a nested frame and a leaf. The last frame is pinned to the
    /// bottom edge.
    fn add_tall_board() -> (State, Uuid, Uuid) {
        let mut state = State::new();
        state.shapes.initialize(40);
        let top = 38333.3;
        let board = add_shape(
            &mut state,
            None,
            (0.0, top, 100.0, top + 600.0),
            TestLayout::None,
        );
        shape_mut(&mut state, board).set_shape_type(Type::Frame(Frame::default()));

        let mut pinned = board;
        for i in 0..3 {
            let y = top + 200.0 * i as f32;
            let frame = add_shape(
                &mut state,
                Some(board),
                (0.0, y, 100.0, y + 200.0),
                TestLayout::Flex,
            );
            let inner = add_shape(
                &mut state,
                Some(frame),
                (0.0, y, 100.0, y + 100.0),
                TestLayout::Flex,
            );
            add_shape(
                &mut state,
                Some(inner),
                (0.0, y, 50.0, y + 50.0),
                TestLayout::None,
            );
            pinned = frame;
        }
        shape_mut(&mut state, pinned).set_constraint_v(Some(ConstraintV::Bottom));
        (state, board, pinned)
    }

    #[test]
    fn test_resize_of_a_tall_board_commits_only_real_moves() {
        let (state, board, pinned) = add_tall_board();

        // Grow the board by half its height from its top edge.
        let top = 38333.3;
        let mut grow = Matrix::scale((1.0, 1.5));
        grow.post_translate(Point::new(0.0, top));
        grow.pre_translate(Point::new(0.0, -top));
        let entry = TransformEntry::from_input(board, grow);
        let result = propagate_modifiers(&state, &[entry], PixelPrecision::Disabled).unwrap();

        for entry in result.iter().filter(|entry| entry.id != board) {
            let displacement = corner_displacement(&state, entry);
            assert!(
                displacement >= 0.01,
                "shape {} is committed for a {displacement} px move",
                entry.id
            );
        }

        let pinned_entry = result.iter().find(|entry| entry.id == pinned);
        let moved = pinned_entry.map(|entry| corner_displacement(&state, entry));
        assert!(
            moved.is_some_and(|d| d > 100.0),
            "pinned frame moved {moved:?}"
        );
    }

    #[test]
    fn test_tiny_input_transform_is_kept() {
        let mut state = State::new();
        state.shapes.initialize(10);
        let rect = (0.0, 38000.0, 100.0, 38050.0);
        let id = add_shape(&mut state, None, rect, TestLayout::None);

        let entry = TransformEntry::from_input(id, Matrix::translate((0.0, 0.005)));
        let result = propagate_modifiers(&state, &[entry], PixelPrecision::Disabled).unwrap();

        let kept = result.iter().find(|entry| entry.id == id);
        assert_eq!(kept.map(|entry| entry.transform), Some(entry.transform));
    }

    /// Tops, in `f64`, that earlier commits stored off the `f32` grid of their magnitude.
    const OFF_GRID_TOPS: [f64; 11] = [
        8176.00048828125,
        14056.00146484375,
        16336.0009765625,
        17655.9990234375,
        22095.9990234375,
        23535.9990234375,
        25695.9990234375,
        27375.9990234375,
        28815.9990234375,
        30255.9990234375,
        32775.998046875,
    ];

    /// An auto-height column board of 322 children of 103.99999916553497 px, 16 px of gap and
    /// padding, whose tops follow the slots `16 + 120k`, except the `off_grid` ones. Returns the
    /// board and the children from top to bottom.
    fn add_tall_column(off_grid: bool) -> (State, Uuid, Vec<Uuid>) {
        const COUNT: usize = 322;
        let mut state = State::new();
        state.shapes.initialize(COUNT + 2);
        let board = add_shape(
            &mut state,
            None,
            (400.0, 0.0, 4800.0, 38656.001696100226_f64 as f32),
            TestLayout::Flex,
        );
        shape_mut(&mut state, board).set_flex_layout_data(
            FlexDirection::Column,
            16.0,
            0.0,
            AlignItems::Start,
            AlignContent::Start,
            JustifyItems::Start,
            JustifyContent::Start,
            WrapType::NoWrap,
            16.0,
            16.0,
            16.0,
            16.0,
        );

        let mut children = Vec::with_capacity(COUNT);
        // Children are stored in reverse: the first one added is the bottom-most.
        for k in (0..COUNT).rev() {
            let slot = (16 + 120 * k) as f64;
            let top = match OFF_GRID_TOPS.iter().find(|t| t.round() == slot) {
                Some(top) if off_grid => *top,
                _ => slot,
            };
            let bottom = top + 103.99999916553497_f64;
            let id = add_shape(
                &mut state,
                Some(board),
                (416.0, top as f32, 4784.0, bottom as f32),
                TestLayout::None,
            );
            children.push(id);
        }
        children.reverse();
        (state, board, children)
    }

    #[test]
    fn test_column_of_children_measured_short_does_not_drift() {
        let (state, board, children) = add_tall_column(true);

        let result = reflow(&state, children[0]);

        let committed: Vec<usize> = children
            .iter()
            .enumerate()
            .filter(|(_, id)| result.iter().any(|entry| entry.id == **id))
            .map(|(k, _)| k)
            .collect();
        assert!(
            committed.len() <= 1 && committed.iter().all(|k| *k == 0),
            "children committed: {committed:?}"
        );
        assert!(
            result.iter().all(|entry| entry.id != board),
            "the board is resized"
        );
    }

    #[test]
    fn test_growing_a_child_of_a_tall_column_moves_the_rest() {
        let (mut state, board, children) = add_tall_column(false);
        let grown = children[100];
        let selrect = state.shapes.get_raw(&grown).unwrap().selrect();
        shape_mut(&mut state, grown).set_selrect(
            selrect.left,
            selrect.top,
            selrect.right,
            selrect.bottom + 10.0,
        );

        let result = reflow(&state, grown);

        for (k, id) in children.iter().enumerate().skip(101) {
            let entry = result.iter().find(|entry| entry.id == *id);
            let moved = entry.map(|entry| corner_displacement(&state, entry));
            assert!(
                moved.is_some_and(|d| (d - 10.0).abs() < 0.05),
                "child {k} moved {moved:?}"
            );
        }
        let (_, before) = size_after(&state, &[], board);
        let (_, after) = size_after(&state, &result, board);
        assert!(
            (after - before - 10.0).abs() < 0.05,
            "board grew from {before} to {after}"
        );
    }

    /// A column board at `top` of `count` children of 10 px at a gap of `gap` (the board is
    /// laid out with `layout_gap`), from top to bottom. A fixed board keeps its height.
    fn add_short_column(
        top: f32,
        count: usize,
        gap: f32,
        layout_gap: f32,
        justify: JustifyContent,
        fixed: bool,
    ) -> (State, Uuid, Vec<Uuid>) {
        let mut state = State::new();
        state.shapes.initialize(count + 2);
        let height = count as f32 * 10.0 + (count - 1) as f32 * gap;
        let board = add_shape(
            &mut state,
            None,
            (0.0, top, 200.0, top + height),
            TestLayout::Flex,
        );
        shape_mut(&mut state, board).set_flex_layout_data(
            FlexDirection::Column,
            layout_gap,
            0.0,
            AlignItems::Start,
            AlignContent::Start,
            JustifyItems::Start,
            justify,
            WrapType::NoWrap,
            0.0,
            0.0,
            0.0,
            0.0,
        );
        if fixed {
            shape_mut(&mut state, board).set_flex_layout_child_data(
                0.0,
                0.0,
                0.0,
                0.0,
                Sizing::Fix,
                Sizing::Fix,
                None,
                None,
                None,
                None,
                None,
                false,
                None,
            );
        }
        let mut children = Vec::with_capacity(count);
        for k in (0..count).rev() {
            let top = top + k as f32 * (10.0 + gap);
            let id = add_shape(
                &mut state,
                Some(board),
                (0.0, top, 100.0, top + 10.0),
                TestLayout::None,
            );
            children.push(id);
        }
        children.reverse();
        (state, board, children)
    }

    #[test]
    fn test_resizing_a_space_between_column_spreads_the_change_over_its_children() {
        let (mut state, board, children) =
            add_short_column(0.0, 150, 2.0, 2.0, JustifyContent::SpaceBetween, true);
        let height = 150.0 * 10.0 + 149.0 * 2.0;
        shape_mut(&mut state, board).set_selrect(0.0, 0.0, 200.0, height + 1.0);

        let result = reflow(&state, children[0]);

        let last = children[149];
        let entry = result.iter().find(|entry| entry.id == last);
        let moved = entry.map(|entry| corner_displacement(&state, entry));
        assert!(
            moved.is_some_and(|d| (d - 1.0).abs() < 0.05),
            "last child moved {moved:?}"
        );
    }

    #[test]
    fn test_resizing_a_space_between_row_low_on_the_canvas_spreads_the_change() {
        let mut state = State::new();
        state.shapes.initialize(152);
        let (top, width) = (38000.0, 150.0 * 10.0 + 149.0 * 2.0);
        let board = add_shape(
            &mut state,
            None,
            (0.0, top, width + 1.0, top + 10.0),
            TestLayout::Flex,
        );
        shape_mut(&mut state, board).set_flex_layout_data(
            FlexDirection::Row,
            0.0,
            2.0,
            AlignItems::Start,
            AlignContent::Start,
            JustifyItems::Start,
            JustifyContent::SpaceBetween,
            WrapType::NoWrap,
            0.0,
            0.0,
            0.0,
            0.0,
        );
        shape_mut(&mut state, board).set_flex_layout_child_data(
            0.0,
            0.0,
            0.0,
            0.0,
            Sizing::Fix,
            Sizing::Fix,
            None,
            None,
            None,
            None,
            None,
            false,
            None,
        );
        let mut children = Vec::with_capacity(150);
        for k in (0..150).rev() {
            let left = k as f32 * 12.0;
            let rect = (left, top, left + 10.0, top + 10.0);
            children.push(add_shape(&mut state, Some(board), rect, TestLayout::None));
        }
        children.reverse();

        let result = reflow(&state, children[0]);

        let last = children[149];
        let entry = result.iter().find(|entry| entry.id == last);
        let moved = entry.map(|entry| corner_displacement(&state, entry));
        assert!(
            moved.is_some_and(|d| (d - 1.0).abs() < 0.05),
            "last child moved {moved:?}"
        );
    }

    #[test]
    fn test_small_gap_change_grows_an_auto_column_by_the_sum_of_its_gaps() {
        let (state, board, children) =
            add_short_column(0.0, 300, 16.0, 16.005, JustifyContent::Start, false);

        let result = reflow(&state, children[0]);

        let (_, before) = size_after(&state, &[], board);
        let (_, after) = size_after(&state, &result, board);
        assert!(
            (after - before - 299.0 * 0.005).abs() < 0.05,
            "board grew from {before} to {after}"
        );
    }

    #[derive(Clone, Copy, PartialEq)]
    enum Tracks {
        /// A row-wrap flex board with two children per track.
        Wrap,
        /// A grid board with one auto row per track and one child per row.
        Grid,
    }

    /// A board of `count` stacked tracks of children `child_height` high at a pitch of
    /// `pitch`, 400..4800 wide, with `padding` on every side and `layout_gap` between tracks.
    /// `height` is the stored height of the board. Fixed boards keep their height and
    /// place the tracks with space between. Children keep the `f32` edges of a child at
    /// `top` (in `f64`) and are added in reverse, as Penpot stores them.
    struct TrackBoard {
        kind: Tracks,
        /// The top of the board.
        top: f32,
        count: usize,
        child_height: f64,
        pitch: f64,
        padding: f32,
        layout_gap: f32,
        height: f32,
        off_grid: bool,
        fixed: bool,
        align: AlignItems,
        /// The second child of each track is 20 px shorter, placed where `align` puts it.
        /// A grid then has two columns, so the taller child sizes the row.
        uneven: bool,
    }

    impl TrackBoard {
        fn aligned(mut self, align: AlignItems) -> Self {
            self.align = align;
            self
        }

        fn uneven(mut self) -> Self {
            self.uneven = true;
            self
        }

        fn at(mut self, top: f32) -> Self {
            self.top = top;
            self
        }

        /// The tall auto-height board of the issue: 322 tracks, 38,656 px.
        fn tall(kind: Tracks, off_grid: bool) -> Self {
            Self {
                kind,
                top: 0.0,
                count: 322,
                child_height: 103.99999916553497,
                pitch: 120.0,
                padding: 16.0,
                layout_gap: 16.0,
                height: 38656.001696100226_f64 as f32,
                off_grid,
                fixed: false,
                align: AlignItems::Start,
                uneven: false,
            }
        }

        /// A board of 10 px tracks at a gap of `gap`, laid out with `layout_gap`.
        fn short(kind: Tracks, count: usize, gap: f32, layout_gap: f32, fixed: bool) -> Self {
            Self {
                kind,
                top: 0.0,
                count,
                child_height: 10.0,
                pitch: 10.0 + gap as f64,
                padding: 0.0,
                layout_gap,
                height: count as f32 * 10.0 + (count - 1) as f32 * gap,
                off_grid: false,
                fixed,
                align: AlignItems::Start,
                uneven: false,
            }
        }

        /// The state, the board and the children from top to bottom.
        fn build(&self) -> (State, Uuid, Vec<Uuid>) {
            let per_track = if self.kind == Tracks::Wrap || self.uneven {
                2
            } else {
                1
            };
            let mut state = State::new();
            state.shapes.initialize(self.count * per_track + 2);
            let layout = if self.kind == Tracks::Wrap {
                TestLayout::Flex
            } else {
                TestLayout::Grid
            };
            let rect = (400.0, self.top, 4800.0, self.top + self.height);
            let board = add_shape(&mut state, None, rect, layout);
            let (align_items, justify_items) = (self.align, JustifyItems::Start);
            let (justify, content) = (JustifyContent::Start, AlignContent::Start);
            let content = if self.fixed {
                AlignContent::SpaceBetween
            } else {
                content
            };
            let padding = self.padding;
            if self.kind == Tracks::Wrap {
                shape_mut(&mut state, board).set_flex_layout_data(
                    FlexDirection::Row,
                    self.layout_gap,
                    0.0,
                    align_items,
                    content,
                    justify_items,
                    justify,
                    WrapType::Wrap,
                    padding,
                    padding,
                    padding,
                    padding,
                );
            } else {
                let shape = shape_mut(&mut state, board);
                shape.set_grid_layout_data(
                    GridDirection::Row,
                    self.layout_gap,
                    0.0,
                    align_items,
                    content,
                    justify_items,
                    justify,
                    padding,
                    padding,
                    padding,
                    padding,
                );
                let rows = GridTrack {
                    track_type: GridTrackType::Auto,
                    value: 0.0,
                };
                let column = GridTrack {
                    track_type: GridTrackType::Fixed,
                    value: (4400.0 - 2.0 * padding) / per_track as f32,
                };
                shape.set_grid_rows(vec![rows; self.count]);
                shape.set_grid_columns(vec![column; per_track]);
            }
            let v_sizing = if self.fixed {
                Sizing::Fix
            } else {
                Sizing::Auto
            };
            shape_mut(&mut state, board).set_flex_layout_child_data(
                0.0,
                0.0,
                0.0,
                0.0,
                Sizing::Fix,
                v_sizing,
                None,
                None,
                None,
                None,
                None,
                false,
                None,
            );

            let width = (4400.0 - 2.0 * padding) / per_track as f32;
            let mut children = Vec::with_capacity(self.count * per_track);
            for k in (0..self.count).rev() {
                let slot = (self.top + padding) as f64 + self.pitch * k as f64;
                let top = match OFF_GRID_TOPS.iter().find(|t| t.round() == slot.round()) {
                    Some(top) if self.off_grid => *top,
                    _ => slot,
                };
                for j in (0..per_track).rev() {
                    let short = self.uneven && j == 1;
                    let offset = match (short, self.align) {
                        (false, _) | (true, AlignItems::Start) => 0.0,
                        (true, AlignItems::Center) => 10.0,
                        (true, _) => 20.0,
                    };
                    let shortfall = if short { 20.0 } else { 0.0 };
                    let top = top + offset;
                    let bottom = top + self.child_height - shortfall;
                    let left = 400.0 + padding + width * j as f32;
                    let id = add_shape(
                        &mut state,
                        Some(board),
                        (left, top as f32, left + width, bottom as f32),
                        TestLayout::None,
                    );
                    children.push(id);
                }
            }
            children.reverse();

            if self.kind == Tracks::Grid {
                let cells = children
                    .iter()
                    .enumerate()
                    .map(|(k, id)| GridCell {
                        row: (k / per_track) as i32 + 1,
                        row_span: 1,
                        column: (k % per_track) as i32 + 1,
                        column_span: 1,
                        align_self: None,
                        justify_self: None,
                        shape: Some(*id),
                    })
                    .collect();
                shape_mut(&mut state, board).set_grid_cells(cells);
            }
            (state, board, children)
        }
    }

    fn assert_nothing_but_the_input_is_committed(
        result: &[TransformEntry],
        input: Uuid,
        children: &[Uuid],
        board: Uuid,
    ) {
        let committed: Vec<usize> = children
            .iter()
            .enumerate()
            .filter(|(_, id)| **id != input && result.iter().any(|entry| entry.id == **id))
            .map(|(k, _)| k)
            .collect();
        assert!(committed.is_empty(), "children committed: {committed:?}");
        assert!(
            result.iter().all(|entry| entry.id != board),
            "the board is resized"
        );
    }

    /// Three tracks at y = 32,776 whose children are stored two `f32` steps (0.0078 px)
    /// short, the most the measuring error allows: no child moves, so an auto-height board
    /// keeps its size, including the deviation of its last track.
    #[test]
    fn test_tracks_short_by_the_measuring_error_keep_the_board_size() {
        for kind in [Tracks::Wrap, Tracks::Grid] {
            let board = TrackBoard {
                kind,
                top: 32760.0,
                count: 3,
                child_height: 103.9921875,
                pitch: 120.0,
                padding: 16.0,
                layout_gap: 16.0,
                height: 376.0,
                off_grid: false,
                fixed: false,
                align: AlignItems::Start,
                uneven: false,
            };
            let (state, board, children) = board.build();
            let result = reflow(&state, children[0]);
            assert_nothing_but_the_input_is_committed(&result, children[0], &children, board);
        }
    }

    #[test]
    fn test_wrapping_tracks_measured_short_do_not_drift() {
        let (state, board, children) = TrackBoard::tall(Tracks::Wrap, true).build();
        let result = reflow(&state, children[0]);
        assert_nothing_but_the_input_is_committed(&result, children[0], &children, board);
    }

    #[test]
    fn test_centered_wrapping_tracks_of_uneven_children_do_not_drift() {
        let board = TrackBoard::tall(Tracks::Wrap, true);
        let (state, board, children) = board.aligned(AlignItems::Center).uneven().build();
        let result = reflow(&state, children[0]);
        assert_nothing_but_the_input_is_committed(&result, children[0], &children, board);
    }

    #[test]
    fn test_centered_grid_tracks_of_uneven_children_do_not_drift() {
        let board = TrackBoard::tall(Tracks::Grid, true);
        let (state, board, children) = board.aligned(AlignItems::Center).uneven().build();
        let result = reflow(&state, children[0]);
        assert_nothing_but_the_input_is_committed(&result, children[0], &children, board);
    }

    #[test]
    fn test_end_aligned_tracks_of_uneven_children_do_not_drift() {
        for kind in [Tracks::Wrap, Tracks::Grid] {
            let board = TrackBoard::tall(kind, true);
            let (state, board, children) = board.aligned(AlignItems::End).uneven().build();
            let result = reflow(&state, children[0]);
            assert_nothing_but_the_input_is_committed(&result, children[0], &children, board);
        }
    }

    /// A wrapping board far from the origin whose tracks each measure two `f32` steps
    /// (0.0078 px) short, the most the measuring error allows. A child moved along the main
    /// axis keeps its track's across position as evidence; losing it would carry four steps
    /// to the next track, past the measuring error, and the tracks below would drift.
    #[test]
    fn test_child_moved_along_a_wrapping_track_does_not_restart_the_drift() {
        const TRACKS: usize = 10;
        let mut state = State::new();
        state.shapes.initialize(2 * TRACKS + 2);
        let board = add_shape(
            &mut state,
            None,
            (32760.0, 32760.0, 33016.0, 34000.0),
            TestLayout::Flex,
        );
        let shape = shape_mut(&mut state, board);
        shape.set_flex_layout_data(
            FlexDirection::Row,
            16.0,
            16.0,
            AlignItems::Start,
            AlignContent::Start,
            JustifyItems::Start,
            JustifyContent::Start,
            WrapType::Wrap,
            16.0,
            16.0,
            16.0,
            16.0,
        );
        shape.set_flex_layout_child_data(
            0.0,
            0.0,
            0.0,
            0.0,
            Sizing::Fix,
            Sizing::Fix,
            None,
            None,
            None,
            None,
            None,
            false,
            None,
        );

        let size = 104.0 - 2.0 * 0.00390625;
        let mut children = Vec::new();
        for i in (0..2 * TRACKS).rev() {
            let (row, column) = (i / 2, i % 2);
            let left = 32776.0 + 120.0 * column as f32;
            let top = 32776.0 + 120.0 * row as f32;
            let rect = (left, top, left + size, top + size);
            children.push(add_shape(&mut state, Some(board), rect, TestLayout::None));
        }
        children.reverse();

        let moved = children[4];
        let selrect = state.shapes.get_raw(&moved).unwrap().selrect();
        shape_mut(&mut state, moved).set_selrect(
            selrect.left + 0.5,
            selrect.top,
            selrect.right + 0.5,
            selrect.bottom,
        );

        let result = reflow(&state, moved);

        assert_nothing_but_the_input_is_committed(&result, moved, &children, board);
        assert!(
            result.iter().any(|entry| entry.id == moved),
            "the moved child is not put back"
        );
    }

    /// A 10x10 grid of auto tracks far from the origin, in a fixed board. Each child measures
    /// one `f32` step (0.0039 px) short of the 104 px slot of its tracks, so the columns and
    /// the rows both drift past `MIN_SIZE` within a few tracks, and every row has children in
    /// drifted columns.
    #[test]
    fn test_grid_rows_drift_is_found_in_a_grid_whose_columns_drift() {
        const TRACKS: usize = 10;
        let mut state = State::new();
        state.shapes.initialize(TRACKS * TRACKS + 2);
        let board = add_shape(
            &mut state,
            None,
            (32760.0, 32760.0, 34000.0, 34000.0),
            TestLayout::Grid,
        );
        let shape = shape_mut(&mut state, board);
        shape.set_grid_layout_data(
            GridDirection::Row,
            16.0,
            16.0,
            AlignItems::Start,
            AlignContent::Start,
            JustifyItems::Start,
            JustifyContent::Start,
            16.0,
            16.0,
            16.0,
            16.0,
        );
        let track = GridTrack {
            track_type: GridTrackType::Auto,
            value: 0.0,
        };
        shape.set_grid_rows(vec![track.clone(); TRACKS]);
        shape.set_grid_columns(vec![track; TRACKS]);
        shape.set_flex_layout_child_data(
            0.0,
            0.0,
            0.0,
            0.0,
            Sizing::Fix,
            Sizing::Fix,
            None,
            None,
            None,
            None,
            None,
            false,
            None,
        );

        let size = 104.0 - 0.00390625;
        let mut children = Vec::new();
        let mut cells = Vec::new();
        for i in (0..TRACKS * TRACKS).rev() {
            let (row, column) = (i / TRACKS, i % TRACKS);
            let left = 32776.0 + 120.0 * column as f32;
            let top = 32776.0 + 120.0 * row as f32;
            let id = add_shape(
                &mut state,
                Some(board),
                (left, top, left + size, top + size),
                TestLayout::None,
            );
            children.push(id);
            cells.push(GridCell {
                row: row as i32 + 1,
                row_span: 1,
                column: column as i32 + 1,
                column_span: 1,
                align_self: None,
                justify_self: None,
                shape: Some(id),
            });
        }
        children.reverse();
        shape_mut(&mut state, board).set_grid_cells(cells);

        let result = reflow(&state, children[0]);
        assert_nothing_but_the_input_is_committed(&result, children[0], &children, board);
    }

    #[test]
    fn test_grid_tracks_measured_short_do_not_drift() {
        let (state, board, children) = TrackBoard::tall(Tracks::Grid, true).build();
        let result = reflow(&state, children[0]);
        assert_nothing_but_the_input_is_committed(&result, children[0], &children, board);
    }

    fn assert_small_row_gap_change_grows_the_board(kind: Tracks) {
        let (state, board, children) = TrackBoard::short(kind, 300, 16.0, 16.005, false).build();
        let result = reflow(&state, children[0]);

        let (_, before) = size_after(&state, &[], board);
        let (_, after) = size_after(&state, &result, board);
        assert!(
            (after - before - 299.0 * 0.005).abs() < 0.05,
            "board grew from {before} to {after}"
        );
    }

    fn assert_resizing_a_space_between_board_moves_its_last_track(kind: Tracks) {
        let (mut state, board, children) = TrackBoard::short(kind, 150, 2.0, 2.0, true).build();
        let height = state.shapes.get_raw(&board).unwrap().selrect().height();
        shape_mut(&mut state, board).set_selrect(400.0, 0.0, 4800.0, height + 1.0);

        let result = reflow(&state, children[0]);

        let last = *children.last().unwrap();
        let entry = result.iter().find(|entry| entry.id == last);
        let moved = entry.map(|entry| corner_displacement(&state, entry));
        assert!(
            moved.is_some_and(|d| (d - 1.0).abs() < 0.05),
            "last track moved {moved:?}"
        );
    }

    #[test]
    fn test_small_row_gap_change_grows_a_wrapping_board() {
        assert_small_row_gap_change_grows_the_board(Tracks::Wrap);
    }

    #[test]
    fn test_small_row_gap_change_grows_a_grid_board() {
        assert_small_row_gap_change_grows_the_board(Tracks::Grid);
    }

    #[test]
    fn test_resizing_a_space_between_wrapping_board_moves_its_last_track() {
        assert_resizing_a_space_between_board_moves_its_last_track(Tracks::Wrap);
    }

    #[test]
    fn test_resizing_a_space_between_grid_board_moves_its_last_track() {
        assert_resizing_a_space_between_board_moves_its_last_track(Tracks::Grid);
    }

    /// Grows `board` by `by` px from its top edge, as a resize handle does.
    fn grow_from_top(state: &State, board: Uuid, by: f32) -> Vec<TransformEntry> {
        let selrect = state.shapes.get_raw(&board).unwrap().selrect();
        let mut grow = Matrix::scale((1.0, (selrect.height() + by) / selrect.height()));
        grow.post_translate(Point::new(0.0, selrect.top));
        grow.pre_translate(Point::new(0.0, -selrect.top));
        let entry = TransformEntry::from_input(board, grow);
        propagate_modifiers(state, &[entry], PixelPrecision::Disabled).unwrap()
    }

    fn assert_last_moved_by(state: &State, result: &[TransformEntry], last: Uuid, by: f32) {
        let entry = result.iter().find(|entry| entry.id == last);
        let moved = entry.map(|entry| corner_displacement(state, entry));
        assert!(
            moved.is_some_and(|d| (d - by).abs() < 0.05),
            "last child moved {moved:?}"
        );
    }

    /// Far from the origin, 1 px spread over 149 gaps is 0.0067 px a gap: less than the
    /// measuring error there, but a real change that must add up. The children move with
    /// the resized board before the layout places them, so none is off by that error.
    #[test]
    fn test_resizing_a_space_between_column_low_on_the_canvas_moves_its_last_child() {
        let (state, board, children) =
            add_short_column(38000.0, 150, 2.0, 2.0, JustifyContent::SpaceBetween, true);
        let result = grow_from_top(&state, board, 1.0);
        assert_last_moved_by(&state, &result, children[149], 1.0);
    }

    #[test]
    fn test_resizing_a_space_between_board_low_on_the_canvas_moves_its_last_track() {
        for kind in [Tracks::Wrap, Tracks::Grid] {
            let board = TrackBoard::short(kind, 150, 2.0, 2.0, true).at(38000.0);
            let (state, board, children) = board.build();
            let result = grow_from_top(&state, board, 1.0);
            assert_last_moved_by(&state, &result, *children.last().unwrap(), 1.0);
        }
    }

    /// A gap edit leaves the children in place, so only the layout can add it up. Far from
    /// the origin, 0.02 px a gap is above the measuring error and must grow the board by
    /// the sum of the gaps.
    fn assert_gap_edit_low_on_the_canvas_grows_the_board(
        state: &State,
        board: Uuid,
        first: Uuid,
    ) -> Vec<TransformEntry> {
        let result = reflow(state, first);
        let (_, before) = size_after(state, &[], board);
        let (_, after) = size_after(state, &result, board);
        assert!(
            (after - before - 299.0 * 0.02).abs() < 0.01,
            "board grew from {before} to {after}"
        );
        result
    }

    #[test]
    fn test_gap_edit_grows_an_auto_column_low_on_the_canvas() {
        let (state, board, children) =
            add_short_column(50000.0, 300, 2.0, 2.02, JustifyContent::Start, false);
        let result = assert_gap_edit_low_on_the_canvas_grows_the_board(&state, board, children[0]);
        // Steps add up relative to the track, not rounded to 0.0195 px each at y = 50,000
        assert_last_moved_by(&state, &result, children[299], 299.0 * 0.02);
    }

    #[test]
    fn test_gap_edit_grows_an_auto_board_of_tracks_low_on_the_canvas() {
        for kind in [Tracks::Wrap, Tracks::Grid] {
            let board = TrackBoard::short(kind, 300, 2.0, 2.02, false).at(50000.0);
            let (state, board, children) = board.build();
            assert_gap_edit_low_on_the_canvas_grows_the_board(&state, board, children[0]);
        }
    }

    #[test]
    fn test_child_off_its_slot_is_moved_back_without_moving_the_rest() {
        let (mut state, _, children) = add_tall_column(false);
        let displaced = children[10];
        let selrect = state.shapes.get_raw(&displaced).unwrap().selrect();
        shape_mut(&mut state, displaced).set_selrect(
            selrect.left,
            selrect.top + 0.5,
            selrect.right,
            selrect.bottom + 0.5,
        );

        let result = reflow(&state, children[0]);

        let entry = result.iter().find(|entry| entry.id == displaced);
        let moved = entry.map(|entry| corner_displacement(&state, entry));
        assert!(
            moved.is_some_and(|d| (d - 0.5).abs() < 0.01),
            "displaced child moved {moved:?}"
        );
        assert!(
            children
                .iter()
                .skip(11)
                .all(|id| result.iter().all(|entry| entry.id != *id)),
            "later children are committed"
        );
    }
}
