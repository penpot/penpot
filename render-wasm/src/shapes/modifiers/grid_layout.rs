use crate::error::{Error, Result};
use crate::math::{self as math, intersect_rays, Bounds, Matrix, Point, Ray, Vector, VectorExt};
use crate::shapes::{
    AlignContent, AlignItems, AlignSelf, Frame, GridCell, GridData, GridTrack, GridTrackType,
    JustifyContent, JustifyItems, JustifySelf, Layout, LayoutData, LayoutItem, Modifier, Shape,
    Type,
};
use crate::state::ShapesPoolRef;
use crate::uuid::Uuid;

use rustc_hash::{FxHashMap, FxHashSet};
use std::collections::VecDeque;

use super::common::{
    clamp_size, has_non_absolute_children, within_measuring_error, GetBounds, MIN_SIZE,
};

const MAX_SIZE: f32 = f32::INFINITY;

#[derive(Debug)]
pub struct CellData<'a> {
    pub shape: Option<&'a Shape>,
    pub anchor: Point,
    pub width: f32,
    pub height: f32,
    pub align_self: Option<AlignSelf>,
    pub justify_self: Option<JustifySelf>,
    pub row: usize,
    pub column: usize,
    pub row_span: usize,
    pub column_span: usize,
}

#[derive(Debug)]
pub struct TrackData {
    pub track_type: GridTrackType,
    pub value: f32,
    pub size: f32,
    pub max_size: f32,
    pub anchor_start: Point,
    pub anchor_end: Point,
}

// FIXME: We might be able to simplify these arguments
#[allow(clippy::too_many_arguments)]
pub fn calculate_tracks(
    is_column: bool,
    shape: &Shape,
    layout_data: &LayoutData,
    grid_data: &GridData,
    layout_bounds: &Bounds,
    cells: &Vec<GridCell>,
    shapes: ShapesPoolRef,
    bounds: &FxHashMap<Uuid, Bounds>,
) -> Vec<TrackData> {
    let auto_layout = if is_column {
        shape.is_layout_horizontal_auto()
    } else {
        shape.is_layout_vertical_auto()
    };

    calculate_sized_tracks(
        is_column,
        auto_layout,
        layout_data,
        grid_data,
        layout_bounds,
        cells,
        shapes,
        bounds,
    )
}

/// The tracks of an axis, sized by their content when `auto_layout`, otherwise laid out in
/// the size of `layout_bounds`.
#[allow(clippy::too_many_arguments)]
fn calculate_sized_tracks(
    is_column: bool,
    auto_layout: bool,
    layout_data: &LayoutData,
    grid_data: &GridData,
    layout_bounds: &Bounds,
    cells: &Vec<GridCell>,
    shapes: ShapesPoolRef,
    bounds: &FxHashMap<Uuid, Bounds>,
) -> Vec<TrackData> {
    let layout_size = if is_column {
        layout_bounds.width() - layout_data.padding_left - layout_data.padding_right
    } else {
        layout_bounds.height() - layout_data.padding_top - layout_data.padding_bottom
    };

    let grid_tracks = if is_column {
        &grid_data.columns
    } else {
        &grid_data.rows
    };

    let mut tracks = init_tracks(grid_tracks, layout_size, auto_layout);
    set_auto_base_size(is_column, &mut tracks, cells, shapes, bounds);
    set_auto_multi_span(is_column, &mut tracks, cells, shapes, bounds);
    set_flex_multi_span(is_column, layout_data, &mut tracks, cells, shapes, bounds);
    set_fr_value(
        is_column,
        layout_data,
        &mut tracks,
        layout_size,
        auto_layout,
    );
    stretch_tracks(
        is_column,
        auto_layout,
        layout_data,
        &mut tracks,
        layout_size,
    );
    assign_anchors(is_column, layout_data, layout_bounds, &mut tracks);
    tracks
}

/// The tracks of one axis at their initial sizes. A grid that hugs its
/// content along the axis sizes its percent tracks by their content, as
/// their percentages would depend on its own size.
fn init_tracks(track: &[GridTrack], size: f32, auto_layout: bool) -> Vec<TrackData> {
    track
        .iter()
        .map(|t| {
            let track_type = if auto_layout && t.track_type == GridTrackType::Percent {
                GridTrackType::Auto
            } else {
                t.track_type
            };
            let (size, max_size) = match track_type {
                GridTrackType::Fixed => (t.value, t.value),
                GridTrackType::Percent => (size * t.value / 100.0, size * t.value / 100.0),
                _ => (MIN_SIZE, MAX_SIZE),
            };
            TrackData {
                track_type,
                value: t.value,
                size,
                max_size,
                anchor_start: Point::new(0.0, 0.0),
                anchor_end: Point::new(0.0, 0.0),
            }
        })
        .collect()
}

/// The size a grid `shape` needs along an axis to hold its content: its
/// tracks at the sizes its children need, with its paddings and gaps, as it
/// sizes itself when it hugs. None when `shape` is no grid.
fn grid_content_size(
    column: bool,
    shape: &Shape,
    shapes: ShapesPoolRef,
    bounds: &FxHashMap<Uuid, Bounds>,
) -> Option<f32> {
    let Type::Frame(Frame {
        layout: Some(Layout::GridLayout(layout_data, grid_data)),
        ..
    }) = &shape.shape_type
    else {
        return None;
    };
    let (track_defs, padding, gap) = if column {
        (
            &grid_data.columns,
            layout_data.padding_left + layout_data.padding_right,
            layout_data.column_gap,
        )
    } else {
        (
            &grid_data.rows,
            layout_data.padding_top + layout_data.padding_bottom,
            layout_data.row_gap,
        )
    };
    let mut tracks = init_tracks(track_defs, 0.0, true);
    set_auto_base_size(column, &mut tracks, &grid_data.cells, shapes, bounds);
    set_auto_multi_span(column, &mut tracks, &grid_data.cells, shapes, bounds);
    set_flex_multi_span(
        column,
        layout_data,
        &mut tracks,
        &grid_data.cells,
        shapes,
        bounds,
    );
    set_fr_value(column, layout_data, &mut tracks, 0.0, true);
    let size = tracks.iter().map(|t| t.size).sum::<f32>()
        + padding
        + tracks.len().saturating_sub(1) as f32 * gap;
    Some(size)
}

/// The size a track takes for `shape` along its axis: that of its margin box,
/// as CSS sizes tracks. A fill child takes its minimum size, and a fill grid
/// at least the size its content needs.
fn min_size(
    column: bool,
    shape: &Shape,
    shapes: ShapesPoolRef,
    bounds: &FxHashMap<Uuid, Bounds>,
) -> f32 {
    let margins = shape
        .layout_item
        .map(|i| {
            if column {
                i.margin_left + i.margin_right
            } else {
                i.margin_top + i.margin_bottom
            }
        })
        .unwrap_or(0.0);
    let fill = if column {
        shape.is_layout_horizontal_fill()
    } else {
        shape.is_layout_vertical_fill()
    };
    let size = if fill {
        let min = shape
            .layout_item
            .and_then(|i| if column { i.min_w } else { i.min_h })
            .unwrap_or(MIN_SIZE);
        grid_content_size(column, shape, shapes, bounds).map_or(min, |content| min.max(content))
    } else if column {
        let bounds = bounds.find(shape);
        bounds.width()
    } else {
        let bounds = bounds.find(shape);
        bounds.height()
    };
    size + margins
}

// Go through cells to adjust auto sizes for span=1. Base is the max of its children
fn set_auto_base_size(
    column: bool,
    tracks: &mut [TrackData],
    cells: &Vec<GridCell>,
    shapes: ShapesPoolRef,
    bounds: &FxHashMap<Uuid, Bounds>,
) {
    for cell in cells {
        let (prop, prop_span) = if column {
            (cell.column, cell.column_span)
        } else {
            (cell.row, cell.row_span)
        };

        if prop_span != 1 || (prop as usize) > tracks.len() {
            continue;
        }

        let track = &mut tracks[(prop - 1) as usize];

        // We change the size for auto+flex tracks
        if track.track_type != GridTrackType::Auto && track.track_type != GridTrackType::Flex {
            continue;
        }

        let Some(shape) = cell.shape.and_then(|id| shapes.get(&id)) else {
            continue;
        };

        let min_size = min_size(column, shape, shapes, bounds);
        track.size = f32::max(track.size, min_size);
    }
}

fn track_index(is_column: bool, c: &GridCell) -> (usize, usize) {
    if is_column {
        (
            (c.column - 1) as usize,
            (c.column + c.column_span - 1) as usize,
        )
    } else {
        ((c.row - 1) as usize, (c.row + c.row_span - 1) as usize)
    }
}

fn has_flex(is_column: bool, cell: &GridCell, tracks: &mut [TrackData]) -> bool {
    let (start, end) = track_index(is_column, cell);
    (start..end).any(|i| tracks[i].track_type == GridTrackType::Flex)
}

// Adjust multi-spaned cells with no flex columns
fn set_auto_multi_span(
    column: bool,
    tracks: &mut [TrackData],
    cells: &[GridCell],
    shapes: ShapesPoolRef,
    bounds: &FxHashMap<Uuid, Bounds>,
) {
    // Remove groups with flex (will be set in flex_multi_span)
    let mut selected_cells: Vec<&GridCell> = cells
        .iter()
        .filter(|c| {
            if column {
                c.column_span > 1
            } else {
                c.row_span > 1
            }
        })
        .filter(|c| !has_flex(column, c, tracks))
        .collect();

    // Sort descendant order of prop-span
    selected_cells.sort_by(|a, b| {
        if column {
            b.column_span.cmp(&a.column_span)
        } else {
            b.row_span.cmp(&a.row_span)
        }
    });

    for cell in selected_cells {
        let Some(child) = cell.shape.and_then(|id| shapes.get(&id)) else {
            continue;
        };

        // Retrieve the value we need to distribute (fixed cell size minus gaps)
        let mut dist = min_size(column, child, shapes, bounds);
        let mut num_auto = 0;

        let (start, end) = track_index(column, cell);

        // Distribute the size between the tracks that already have a set value
        for track in tracks[start..end].iter() {
            dist -= track.size;

            if track.track_type == GridTrackType::Auto {
                num_auto += 1;
            }
        }

        // If we still have more space we distribute equally between all auto tracks
        while dist > MIN_SIZE && num_auto > 0 {
            let rest = dist / num_auto as f32;

            // Distribute the space between auto tracks
            for track in tracks[start..end].iter_mut() {
                if track.track_type == GridTrackType::Auto {
                    // dist = dist - track[i].size;
                    let new_size = if track.size + rest < track.max_size {
                        track.size + rest
                    } else {
                        num_auto -= 1;
                        track.max_size
                    };

                    let aloc = new_size - track.size;
                    dist -= aloc;
                    track.size += aloc;
                }
            }
        }
    }
}

// Adjust multi-spaned cells with flex columns
fn set_flex_multi_span(
    column: bool,
    layout_data: &LayoutData,
    tracks: &mut [TrackData],
    cells: &[GridCell],
    shapes: ShapesPoolRef,
    bounds: &FxHashMap<Uuid, Bounds>,
) {
    // Remove groups without flex
    let mut selected_cells: Vec<&GridCell> = cells
        .iter()
        .filter(|c| {
            if column {
                c.column_span > 1
            } else {
                c.row_span > 1
            }
        })
        .filter(|c| has_flex(column, c, tracks))
        .collect();

    // Sort descendant order of prop-span
    selected_cells.sort_by(|a, b| {
        if column {
            b.column_span.cmp(&a.column_span)
        } else {
            b.row_span.cmp(&a.row_span)
        }
    });

    let gap_value = if column {
        layout_data.column_gap
    } else {
        layout_data.row_gap
    };

    // Retrieve the value that we need to distribute and the number of frs
    for cell in selected_cells {
        let Some(child) = cell.shape.and_then(|id| shapes.get(&id)) else {
            continue;
        };

        // Retrieve the value we need to distribute (fixed cell size minus gaps)
        let (start, end) = track_index(column, cell);
        let gaps = (end - start - 1) as f32 * gap_value;
        let mut dist = min_size(column, child, shapes, bounds) - gaps;
        let mut num_flex = 0.0;

        // Distribute the size between the tracks that already have a set value
        for track in tracks[start..end].iter() {
            match track.track_type {
                GridTrackType::Flex => {
                    num_flex += track.value;
                }
                _ => {
                    dist -= track.size;
                }
            }
        }

        if dist <= MIN_SIZE {
            // No space available to distribute
            continue;
        }

        let alloc = dist / num_flex;

        // Distribute the space between flex tracks in proportion to the division
        for track in tracks[start..end].iter_mut() {
            if track.track_type == GridTrackType::Flex {
                track.size = alloc.clamp(track.size, track.max_size);
            }
        }
    }
}

// Calculate the `fr` unit and adjust the size
fn set_fr_value(
    column: bool,
    layout_data: &LayoutData,
    tracks: &mut [TrackData],
    layout_size: f32,
    auto_layout: bool,
) {
    let tot_gap: f32 = if column {
        layout_data.column_gap * (tracks.len() as f32 - 1.0)
    } else {
        layout_data.row_gap * (tracks.len() as f32 - 1.0)
    };

    let mut tot_size_nofr = tot_gap;
    let mut tot_frs = 0.0;
    let mut cur_fr_value = 0.0;

    for t in tracks.iter() {
        if t.track_type == GridTrackType::Flex {
            tot_frs += t.value;
            // A 0fr track takes no free space, so it sets no minimum
            if t.value > 0.0 {
                cur_fr_value = f32::max(t.size / t.value, cur_fr_value);
            }
        } else {
            tot_size_nofr += t.size;
        }
    }

    let fr_space = f32::max(0.0, layout_size - tot_size_nofr);

    let mut fr_value = if auto_layout {
        // If auto_layout we assign the max fr
        cur_fr_value
    } else if tot_frs > 0.0 {
        fr_space / tot_frs
    } else {
        0.0
    };

    if !auto_layout && tot_frs > 0.0 {
        loop {
            // While there is still tracks that can take more size
            let mut pending = fr_space;
            let mut free_frs = 0;

            for t in tracks.iter() {
                if t.track_type == GridTrackType::Flex {
                    // Use the current fr size
                    let current = t.value * fr_value;

                    if t.size > current {
                        // If it's not enough psace to allocate, this is full. Cannot grow anymore.
                        pending -= t.size;
                    } else {
                        // Otherwise, this track can still grow
                        free_frs += 1;
                        pending -= current;
                    }
                }
            }
            // We finish when we cannot reduce the tracks more or we've allocated all
            // the space
            if free_frs == 0 || pending >= -0.01 {
                break;
            }

            fr_value += pending / free_frs as f32;
        }
    }

    // Assign the fr_value to the flex tracks
    tracks
        .iter_mut()
        .filter(|t| t.track_type == GridTrackType::Flex)
        .for_each(|t| t.size = (fr_value * t.value).clamp(t.size, t.max_size));
}

fn stretch_tracks(
    column: bool,
    auto_layout: bool,
    layout_data: &LayoutData,
    tracks: &mut [TrackData],
    layout_size: f32,
) {
    if tracks.is_empty()
        || auto_layout
        || (column && layout_data.justify_content != JustifyContent::Stretch)
        || (!column && layout_data.align_content != AlignContent::Stretch)
    {
        return;
    }

    // An empty track list has no gap
    let gaps = tracks.len().saturating_sub(1) as f32;
    let tot_gap: f32 = if column {
        layout_data.column_gap * gaps
    } else {
        layout_data.row_gap * gaps
    };

    // Total size already used
    let tot_size: f32 = tracks.iter().map(|t| t.size).sum::<f32>() + tot_gap;

    let auto_tracks = tracks
        .iter_mut()
        .filter(|t| t.track_type == GridTrackType::Auto)
        .count() as f32;

    let free_space = layout_size - tot_size;

    if free_space <= 0.0 {
        return;
    }

    let add_size = free_space / auto_tracks;

    // Assign the space to the FRS
    tracks
        .iter_mut()
        .filter(|t| t.track_type == GridTrackType::Auto)
        .for_each(|t| t.size = f32::min(t.max_size, t.size + add_size));
}

fn justify_to_align(justify: JustifyContent) -> AlignContent {
    match justify {
        JustifyContent::Start => AlignContent::Start,
        JustifyContent::End => AlignContent::End,
        JustifyContent::Center => AlignContent::Center,
        JustifyContent::SpaceBetween => AlignContent::SpaceBetween,
        JustifyContent::SpaceAround => AlignContent::SpaceAround,
        JustifyContent::SpaceEvenly => AlignContent::SpaceEvenly,
        JustifyContent::Stretch => AlignContent::Stretch,
    }
}

fn assign_anchors(
    column: bool,
    layout_data: &LayoutData,
    layout_bounds: &Bounds,
    tracks: &mut Vec<TrackData>,
) {
    let tot_track_length = tracks.iter().map(|t| t.size).sum::<f32>();

    let mut cursor = layout_bounds.nw;

    let (v, gap, size, padding_start, padding_end, align) = if column {
        (
            layout_bounds.hv(1.0),
            layout_data.column_gap,
            layout_bounds.width(),
            layout_data.padding_left,
            layout_data.padding_right,
            justify_to_align(layout_data.justify_content),
        )
    } else {
        (
            layout_bounds.vv(1.0),
            layout_data.row_gap,
            layout_bounds.height(),
            layout_data.padding_top,
            layout_data.padding_bottom,
            layout_data.align_content,
        )
    };

    let tot_gap = if tracks.is_empty() {
        0.0
    } else {
        gap * (tracks.len() - 1) as f32
    };
    let tot_size = tot_track_length + tot_gap;
    let padding = padding_start + padding_end;
    let pad_size = size - padding;

    let (real_margin, real_gap) = match align {
        AlignContent::End => (size - padding_end - tot_size, gap),
        AlignContent::Center => ((size - tot_size) / 2.0, gap),
        AlignContent::SpaceAround => {
            let effective_gap = (pad_size - tot_track_length) / tracks.len() as f32;
            (padding_start + effective_gap / 2.0, effective_gap)
        }
        // Fewer than two tracks leave no space between them to share
        AlignContent::SpaceBetween if tracks.len() < 2 => (padding_start, gap),
        AlignContent::SpaceBetween => (
            padding_start,
            f32::max(
                gap,
                (pad_size - tot_track_length) / (tracks.len() - 1) as f32,
            ),
        ),
        _ => (padding_start + 0.0, gap),
    };

    cursor += v * real_margin;

    for track in tracks {
        track.anchor_start = cursor;
        track.anchor_end = cursor + (v * track.size);
        cursor = track.anchor_end + (v * real_gap);
    }
}

fn cell_bounds(
    layout_bounds: &Bounds,
    column_start: Point,
    column_end: Point,
    row_start: Point,
    row_end: Point,
) -> Option<Bounds> {
    let hv = layout_bounds.hv(1.0);
    let vv = layout_bounds.vv(1.0);
    let nw = intersect_rays(&Ray::new(column_start, vv), &Ray::new(row_start, hv))?;
    let ne = intersect_rays(&Ray::new(column_end, vv), &Ray::new(row_start, hv))?;
    let sw = intersect_rays(&Ray::new(column_start, vv), &Ray::new(row_end, hv))?;
    let se = intersect_rays(&Ray::new(column_end, vv), &Ray::new(row_end, hv))?;
    Some(Bounds::new(nw, ne, se, sw))
}

pub fn create_cell_data<'a>(
    layout_bounds: &Bounds,
    children: &FxHashSet<Uuid>,
    shapes: ShapesPoolRef<'a>,
    cells: &Vec<GridCell>,
    column_tracks: &[TrackData],
    row_tracks: &[TrackData],
    allow_empty: bool,
) -> Vec<CellData<'a>> {
    let mut result = Vec::<CellData<'a>>::new();

    for cell in cells {
        let shape: Option<&Shape> = if let Some(shape_id) = cell.shape {
            if !children.contains(&shape_id) {
                None
            } else {
                shapes.get(&shape_id)
            }
        } else {
            None
        };

        if !allow_empty && shape.is_none() {
            continue;
        }

        let column_start = (cell.column - 1) as usize;
        let column_end = (cell.column + cell.column_span - 2) as usize;
        let row_start = (cell.row - 1) as usize;
        let row_end = (cell.row + cell.row_span - 2) as usize;

        if column_start >= column_tracks.len()
            || column_end >= column_tracks.len()
            || row_start >= row_tracks.len()
            || row_end >= row_tracks.len()
        {
            continue;
        }

        let Some(cell_bounds) = cell_bounds(
            layout_bounds,
            column_tracks[column_start].anchor_start,
            column_tracks[column_end].anchor_end,
            row_tracks[row_start].anchor_start,
            row_tracks[row_end].anchor_end,
        ) else {
            continue;
        };

        result.push(CellData {
            shape,
            anchor: cell_bounds.nw,
            width: cell_bounds.width(),
            height: cell_bounds.height(),
            align_self: cell.align_self,
            justify_self: cell.justify_self,
            row: row_start,
            column: column_start,
            row_span: row_end - row_start + 1,
            column_span: column_end - column_start + 1,
        });
    }

    result
}

pub fn grid_cell_data<'a>(
    shape: &Shape,
    shapes: ShapesPoolRef<'a>,
    allow_empty: bool,
) -> Vec<CellData<'a>> {
    let Type::Frame(Frame {
        layout: Some(Layout::GridLayout(layout_data, grid_data)),
        ..
    }) = &shape.shape_type
    else {
        return vec![];
    };

    let bounds = &mut FxHashMap::<Uuid, Bounds>::default();
    let layout_bounds = shape.bounds();
    let children: FxHashSet<Uuid> = shape.children_ids_iter(false).copied().collect();

    let column_tracks = calculate_tracks(
        true,
        shape,
        layout_data,
        grid_data,
        &layout_bounds,
        &grid_data.cells,
        shapes,
        bounds,
    );

    let row_tracks = calculate_tracks(
        false,
        shape,
        layout_data,
        grid_data,
        &layout_bounds,
        &grid_data.cells,
        shapes,
        bounds,
    );

    create_cell_data(
        &layout_bounds,
        &children,
        shapes,
        &grid_data.cells,
        &column_tracks,
        &row_tracks,
        allow_empty,
    )
}

// Returns `(h, v)` such that `p = hv * h + vv * v`: the coordinates of `p` along the
// frame's unit axes. The axes need not be perpendicular, as in a skewed frame.
fn frame_coords(p: &Point, hv: Vector, vv: Vector) -> (f32, f32) {
    let det = hv.x * vv.y - hv.y * vv.x;
    if det.abs() < f32::EPSILON {
        return (hv.x * p.x + hv.y * p.y, vv.x * p.x + vv.y * p.y);
    }
    (
        (p.x * vv.y - p.y * vv.x) / det,
        (hv.x * p.y - hv.y * p.x) / det,
    )
}

// Returns `(h_min, v_min, h_size, v_size)` — the child's bounding box expressed in the
// layout frame's own coordinate system (its coordinates along the `hv`/`vv` unit vectors).
//
// Using the frame axes rather than screen x/y is necessary when the parent grid frame
// is itself rotated or skewed: in that case `max_x - min_x` is the screen-AABB width,
// which differs from the width measured along the frame's horizontal axis.
fn child_frame_aabb(child_bounds: &Bounds, hv: Vector, vv: Vector) -> (f32, f32, f32, f32) {
    let corners = child_bounds.points();
    let mut h_min = f32::INFINITY;
    let mut h_max = f32::NEG_INFINITY;
    let mut v_min = f32::INFINITY;
    let mut v_max = f32::NEG_INFINITY;
    for p in &corners {
        let (h, v) = frame_coords(p, hv, vv);
        if h < h_min {
            h_min = h;
        }
        if h > h_max {
            h_max = h;
        }
        if v < v_min {
            v_min = v;
        }
        if v > v_max {
            v_max = v;
        }
    }
    (h_min, v_min, h_max - h_min, v_max - v_min)
}

/// Where a child sits in its cell along one axis.
#[derive(Clone, Copy)]
enum CellAlignment {
    Start,
    Center,
    End,
}

/// The offset of a child of `child_size` in a cell of `cell_size` along one
/// axis, as CSS places its margin box: after its start margin, centered with
/// its margins, or before its end margin.
fn cell_offset(
    alignment: CellAlignment,
    cell_size: f32,
    child_size: f32,
    margin_start: f32,
    margin_end: f32,
) -> f32 {
    match alignment {
        CellAlignment::Start => margin_start,
        CellAlignment::Center => (cell_size - child_size + margin_start - margin_end) / 2.0,
        CellAlignment::End => cell_size - child_size - margin_end,
    }
}

fn child_position(
    child: &Shape,
    layout_bounds: &Bounds,
    layout_data: &LayoutData,
    child_bounds: &Bounds,
    layout_item: Option<LayoutItem>,
    cell: &CellData,
) -> Point {
    let hv = layout_bounds.hv(1.0);
    let vv = layout_bounds.vv(1.0);

    let margin_left = layout_item.map(|i| i.margin_left).unwrap_or(0.0);
    let margin_top = layout_item.map(|i| i.margin_top).unwrap_or(0.0);
    let margin_right = layout_item.map(|i| i.margin_right).unwrap_or(0.0);
    let margin_bottom = layout_item.map(|i| i.margin_bottom).unwrap_or(0.0);

    // Project corners onto the frame's own axes so that both a rotated child *and* a
    // rotated parent frame are handled correctly.  For an axis-aligned frame this
    // reduces to max_x-min_x / max_y-min_y, so non-rotated layouts are unaffected.
    let (_, _, child_width, child_height) = child_frame_aabb(child_bounds, hv, vv);

    let valign = match (cell.align_self, layout_data.align_items) {
        (Some(AlignSelf::Start), _) => CellAlignment::Start,
        (Some(AlignSelf::Center), _) => CellAlignment::Center,
        (Some(AlignSelf::End), _) => CellAlignment::End,
        (_, AlignItems::Center) => CellAlignment::Center,
        (_, AlignItems::End) => CellAlignment::End,
        _ => CellAlignment::Start,
    };
    let vpos = cell_offset(valign, cell.height, child_height, margin_top, margin_bottom);

    let vpos = if child.is_layout_vertical_fill() {
        margin_top
    } else {
        vpos
    };

    let halign = match (cell.justify_self, layout_data.justify_items) {
        (Some(JustifySelf::Start), _) => CellAlignment::Start,
        (Some(JustifySelf::Center), _) => CellAlignment::Center,
        (Some(JustifySelf::End), _) => CellAlignment::End,
        (_, JustifyItems::Center) => CellAlignment::Center,
        (_, JustifyItems::End) => CellAlignment::End,
        _ => CellAlignment::Start,
    };
    let hpos = cell_offset(halign, cell.width, child_width, margin_left, margin_right);

    let hpos = if child.is_layout_horizontal_fill() {
        margin_left
    } else {
        hpos
    };

    cell.anchor + vv * vpos + hv * hpos
}

/// Where a grid child goes in its cell: the resize it needs, if any, the position its
/// reference corner must reach and the reference corner now.
#[derive(Clone)]
struct Placement {
    resize: Option<Matrix>,
    position: Point,
    child_ref: Point,
}

impl Placement {
    /// The move that takes the child to its position.
    fn delta(&self) -> Vector {
        Vector::new_points(&self.child_ref, &self.position)
    }
}

fn place_child(
    child: &Shape,
    child_bounds: &Bounds,
    cell: &CellData,
    layout_bounds: &Bounds,
    layout_data: &LayoutData,
) -> Placement {
    // Compute frame-axis projections once; used for both sizing and positioning.
    let hv = layout_bounds.hv(1.0);
    let vv = layout_bounds.vv(1.0);
    let (h_min, v_min, child_frame_w, child_frame_h) = child_frame_aabb(child_bounds, hv, vv);

    // resize_matrix scales the child in the parent's local frame coordinate system
    // by (new_width / child_bounds.width()) in the h-axis and
    // (new_height / child_bounds.height()) in the v-axis.  For a rotated child the
    // frame-projected extent differs from the intrinsic bounds dimensions, so we
    // back-calculate the intrinsic target that will produce the desired
    // frame-projected extent.
    let mut new_width = child_bounds.width();
    if child.is_layout_horizontal_fill() {
        let margin_left = child.layout_item.map(|i| i.margin_left).unwrap_or(0.0);
        let margin_right = child.layout_item.map(|i| i.margin_right).unwrap_or(0.0);
        let target_frame_w = cell.width - margin_left - margin_right;
        new_width = if child_frame_w > MIN_SIZE {
            target_frame_w * child_bounds.width() / child_frame_w
        } else {
            target_frame_w
        };
        let min_width = child.layout_item.and_then(|i| i.min_w).unwrap_or(MIN_SIZE);
        let max_width = child.layout_item.and_then(|i| i.max_w).unwrap_or(MAX_SIZE);
        new_width = new_width.clamp(min_width, max_width);
    }

    let mut new_height = child_bounds.height();
    if child.is_layout_vertical_fill() {
        let margin_top = child.layout_item.map(|i| i.margin_top).unwrap_or(0.0);
        let margin_bottom = child.layout_item.map(|i| i.margin_bottom).unwrap_or(0.0);
        let target_frame_h = cell.height - margin_top - margin_bottom;
        new_height = if child_frame_h > MIN_SIZE {
            target_frame_h * child_bounds.height() / child_frame_h
        } else {
            target_frame_h
        };
        let min_height = child.layout_item.and_then(|i| i.min_h).unwrap_or(MIN_SIZE);
        let max_height = child.layout_item.and_then(|i| i.max_h).unwrap_or(MAX_SIZE);
        new_height = new_height.clamp(min_height, max_height);
    }

    let resize = ((new_width - child_bounds.width()).abs() > MIN_SIZE
        || (new_height - child_bounds.height()).abs() > MIN_SIZE)
        .then(|| math::resize_matrix(layout_bounds, child_bounds, new_width, new_height));

    let position = child_position(
        child,
        layout_bounds,
        layout_data,
        child_bounds,
        child.layout_item,
        cell,
    );

    // Compute the child's reference point in the frame's coordinate system.
    // For a rotated parent frame, (min_x, min_y) is wrong because it is the
    // screen-AABB corner, not the frame-axis-aligned corner.
    // child_ref = h_min * hv + v_min * vv gives the world-space point whose
    // frame coordinates are the child's minima along those axes —
    // the "top-left in frame coordinates".
    //
    // For fill axes, resize_matrix scales local-x/y by (new_w / child_bounds.width())
    // anchored at nw. This shifts h_min/v_min: the post-resize minimum is
    //   h_min_new = nw_h + (h_min - nw_h) * scale_w
    // We must translate FROM this post-resize minimum, not the pre-resize one.
    let (nw_h, nw_v) = frame_coords(&child_bounds.nw, hv, vv);
    let h_anchor = if child.is_layout_horizontal_fill() && child_bounds.width() > MIN_SIZE {
        let scale_w = new_width / child_bounds.width();
        nw_h + (h_min - nw_h) * scale_w
    } else {
        h_min
    };
    let v_anchor = if child.is_layout_vertical_fill() && child_bounds.height() > MIN_SIZE {
        let scale_h = new_height / child_bounds.height();
        nw_v + (v_min - nw_v) * scale_h
    } else {
        v_min
    };
    let child_ref = Point::new(
        h_anchor * hv.x + v_anchor * vv.x,
        h_anchor * hv.y + v_anchor * vv.y,
    );

    Placement {
        resize,
        position,
        child_ref,
    }
}

/// How far the tracks of an axis really sit from their computed anchors, per track, in
/// the direction `axis`, followed by how far the end of the last track sits, which sizes
/// a board by its content. Tracks add the errors of measuring their children's edges in
/// `f32` up: when every child that starts in a track and spans only it is not resized and
/// sits off its cell, along `axis`, by no more than that error, the next tracks start
/// from where the children are. A resized child, a larger deviation, or a track without such
/// children adds nothing, so a real change spread over the tracks still adds up. The
/// position across `axis` is not checked: the other axis drifts the same way, and a
/// child that really moves across still sits within the error along `axis`.
fn axis_shifts(axis: Vector, track_count: usize, placements: &[(usize, Placement)]) -> Vec<f32> {
    let mut by_track: Vec<Vec<&Placement>> = vec![Vec::new(); track_count];
    for (track, placement) in placements {
        by_track[*track].push(placement);
    }

    let mut shift = 0.0;
    let mut shifts: Vec<f32> = by_track
        .iter()
        .map(|children| {
            let current = shift;
            let moved = axis * current;
            let mut deviation = None;
            let all_in_place = children.iter().all(|placement| {
                let off =
                    within_measuring_error(axis, placement.child_ref, placement.position + moved);
                if let Some(off) = off {
                    deviation.get_or_insert(off);
                }
                placement.resize.is_none() && off.is_some()
            });
            if all_in_place {
                shift += deviation.unwrap_or(0.0);
            }
            current
        })
        .collect();
    shifts.push(shift);
    shifts
}

/// The shifts of the column and row tracks (see `axis_shifts`) for the cells as they are
/// placed now. Nothing shifts with a single track on each axis.
#[allow(clippy::too_many_arguments)]
fn track_shifts(
    layout_bounds: &Bounds,
    layout_data: &LayoutData,
    children: &FxHashSet<Uuid>,
    shapes: ShapesPoolRef,
    grid_cells: &Vec<GridCell>,
    column_tracks: &[TrackData],
    row_tracks: &[TrackData],
    bounds: &FxHashMap<Uuid, Bounds>,
) -> (Vec<f32>, Vec<f32>) {
    let no_shift = (
        vec![0.0; column_tracks.len() + 1],
        vec![0.0; row_tracks.len() + 1],
    );
    if column_tracks.len() <= 1 && row_tracks.len() <= 1 {
        return no_shift;
    }

    let cells = create_cell_data(
        layout_bounds,
        children,
        shapes,
        grid_cells,
        column_tracks,
        row_tracks,
        false,
    );
    let mut by_column = Vec::new();
    let mut by_row = Vec::new();
    for cell in cells.iter() {
        let Some(child) = cell.shape else { continue };
        let child_bounds = bounds.find(child);
        let placement = place_child(child, &child_bounds, cell, layout_bounds, layout_data);
        if cell.column_span == 1 {
            by_column.push((cell.column, placement.clone()));
        }
        if cell.row_span == 1 {
            by_row.push((cell.row, placement));
        }
    }

    (
        axis_shifts(layout_bounds.hv(1.0), column_tracks.len(), &by_column),
        axis_shifts(layout_bounds.vv(1.0), row_tracks.len(), &by_row),
    )
}

/// Moves each track of an axis by its shift along `axis`.
fn shift_tracks(tracks: &mut [TrackData], shifts: &[f32], axis: Vector) {
    for (track, shift) in tracks.iter_mut().zip(shifts) {
        track.anchor_start += axis * *shift;
        track.anchor_end += axis * *shift;
    }
}

pub fn reflow_grid_layout(
    shape: &Shape,
    layout_data: &LayoutData,
    grid_data: &GridData,
    shapes: ShapesPoolRef,
    bounds: &mut FxHashMap<Uuid, Bounds>,
) -> Result<VecDeque<Modifier>> {
    let mut result = VecDeque::new();
    // Flat bounds have no axis to lay out on nor a size to scale from.
    let mut layout_bounds = bounds.find(shape).with_min_size(MIN_SIZE);
    let children: FxHashSet<Uuid> = shape.children_ids_iter(true).copied().collect();

    let mut column_tracks = calculate_tracks(
        true,
        shape,
        layout_data,
        grid_data,
        &layout_bounds,
        &grid_data.cells,
        shapes,
        bounds,
    );

    let mut row_tracks = calculate_tracks(
        false,
        shape,
        layout_data,
        grid_data,
        &layout_bounds,
        &grid_data.cells,
        shapes,
        bounds,
    );

    let track_shifts_now =
        |layout_bounds: &Bounds, column_tracks: &[TrackData], row_tracks: &[TrackData]| {
            track_shifts(
                layout_bounds,
                layout_data,
                &children,
                shapes,
                &grid_data.cells,
                column_tracks,
                row_tracks,
                bounds,
            )
        };
    let (mut column_shifts, mut row_shifts) =
        track_shifts_now(&layout_bounds, &column_tracks, &row_tracks);

    // Like the CLJS layout, skip auto-size when every child is absolute: the
    // size comes from the tracks, and hidden children still count.
    let auto_width = shape.is_layout_horizontal_auto();
    let auto_height = shape.is_layout_vertical_auto();
    let auto_scale = if (auto_width || auto_height) && has_non_absolute_children(shape, shapes) {
        let width = layout_bounds.width();
        let height = layout_bounds.height();

        // The end of the last track, where the children really are
        let content_width = column_tracks.iter().map(|t| t.size).sum::<f32>()
            + column_shifts.last().copied().unwrap_or(0.0)
            + layout_data.padding_left
            + layout_data.padding_right
            + column_tracks.len().saturating_sub(1) as f32 * layout_data.column_gap;
        let content_height = row_tracks.iter().map(|t| t.size).sum::<f32>()
            + row_shifts.last().copied().unwrap_or(0.0)
            + layout_data.padding_top
            + layout_data.padding_bottom
            + row_tracks.len().saturating_sub(1) as f32 * layout_data.row_gap;

        // A board sized by its content keeps its own minimum and maximum sizes, as the
        // generated CSS does
        let item = shape.layout_item;
        let new_width = if auto_width {
            clamp_size(
                content_width,
                item.and_then(|i| i.min_w),
                item.and_then(|i| i.max_w),
            )
        } else {
            width
        };
        let new_height = if auto_height {
            clamp_size(
                content_height,
                item.and_then(|i| i.min_h),
                item.and_then(|i| i.max_h),
            )
        } else {
            height
        };

        let parent_transform = layout_bounds.transform_matrix().unwrap_or_default();

        let parent_transform_inv = &parent_transform.invert().ok_or(Error::RecoverableError(
            "Failed to invert parent transform".to_string(),
        ))?;
        let origin = parent_transform_inv.map_point(layout_bounds.nw);

        let scale_width = if auto_width { new_width / width } else { 1.0 };
        let scale_height = if auto_height {
            new_height / height
        } else {
            1.0
        };

        let mut scale = Matrix::scale((scale_width, scale_height));
        scale.post_translate(origin);
        scale.post_concat(&parent_transform);
        scale.pre_translate(-origin);
        scale.pre_concat(parent_transform_inv);

        // When those sizes change the size of the board, the tracks of the constrained axes
        // are sized and placed again in that size, and so are the children in their cells.
        // The tracks of the other axis keep their sizes, which gave the board its size on
        // that axis (a percentage would otherwise be measured again in it): they are only
        // placed again in the new bounds
        let fixed_width = auto_width && (new_width - content_width).abs() > MIN_SIZE;
        let fixed_height = auto_height && (new_height - content_height).abs() > MIN_SIZE;
        let layout_bounds_after = layout_bounds.transform(&scale);

        if fixed_width || fixed_height {
            layout_bounds = layout_bounds_after;
            for (is_column, fixed, tracks) in [
                (true, fixed_width, &mut column_tracks),
                (false, fixed_height, &mut row_tracks),
            ] {
                if fixed {
                    *tracks = calculate_sized_tracks(
                        is_column,
                        false,
                        layout_data,
                        grid_data,
                        &layout_bounds,
                        &grid_data.cells,
                        shapes,
                        bounds,
                    );
                } else {
                    assign_anchors(is_column, layout_data, &layout_bounds, tracks);
                }
            }
            (column_shifts, row_shifts) =
                track_shifts_now(&layout_bounds, &column_tracks, &row_tracks);
        }

        Some((scale, layout_bounds_after))
    } else {
        None
    };

    shift_tracks(&mut column_tracks, &column_shifts, layout_bounds.hv(1.0));
    shift_tracks(&mut row_tracks, &row_shifts, layout_bounds.vv(1.0));

    let cells = create_cell_data(
        &layout_bounds,
        &children,
        shapes,
        &grid_data.cells,
        &column_tracks,
        &row_tracks,
        false,
    );

    for cell in cells.iter() {
        let Some(child) = cell.shape else { continue };
        let child_bounds = bounds.find(child);
        let placement = place_child(child, &child_bounds, cell, &layout_bounds, layout_data);

        let mut transform = Matrix::default();

        let mut force_reflow = false;
        if let Some(resize) = &placement.resize {
            // When the child is a fill it needs to be reflown
            force_reflow = true;
            transform.post_concat(resize);
        }

        let delta_v = placement.delta();
        if delta_v.x.abs() > MIN_SIZE || delta_v.y.abs() > MIN_SIZE {
            transform.post_concat(&Matrix::translate(delta_v));
        }

        // Skip identity: propagating it fans out through the whole subtree.
        if !math::identitish(&transform) {
            result.push_back(Modifier::transform_propagate(child.id, transform));
            if child.has_layout() {
                result.push_back(Modifier::reflow(child.id, force_reflow));
            }
        }
    }

    if let Some((scale, layout_bounds_after)) = auto_scale {
        result.push_back(Modifier::parent(shape.id, scale));
        bounds.insert(shape.id, layout_bounds_after);
    }

    Ok(result)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn flex_track(value: f32, size: f32) -> TrackData {
        TrackData {
            track_type: GridTrackType::Flex,
            value,
            size,
            max_size: MAX_SIZE,
            anchor_start: Point::default(),
            anchor_end: Point::default(),
        }
    }

    fn layout_data() -> LayoutData {
        LayoutData {
            align_items: AlignItems::Start,
            align_content: AlignContent::Start,
            justify_items: JustifyItems::Start,
            justify_content: JustifyContent::Start,
            padding_top: 0.0,
            padding_right: 0.0,
            padding_bottom: 0.0,
            padding_left: 0.0,
            row_gap: 0.0,
            column_gap: 0.0,
        }
    }

    // A 0fr track in a board that hugs its content gave an infinite fr
    // unit, then NaN track sizes and NaN positions for every child (#12463).
    #[test]
    fn auto_layout_with_zero_fr_track_keeps_finite_sizes() {
        let mut tracks = vec![
            flex_track(1.0, 24.0),
            flex_track(0.0, 24.0),
            flex_track(1.0, 24.0),
        ];

        set_fr_value(true, &layout_data(), &mut tracks, MIN_SIZE, true);

        assert!(tracks.iter().all(|t| t.size.is_finite()));
        assert_eq!(tracks[0].size, 24.0);
        assert_eq!(tracks[1].size, 24.0);
    }

    // With a fixed size and every flex track at 0fr, the fr unit was a
    // division by zero and the loop that spreads free space never ended
    // (#13441).
    #[test]
    fn fixed_layout_with_only_zero_fr_tracks_keeps_content_size() {
        let mut tracks = vec![flex_track(0.0, 24.0)];

        set_fr_value(false, &layout_data(), &mut tracks, 100.0, false);

        assert_eq!(tracks[0].size, 24.0);
    }

    #[test]
    fn fixed_layout_with_only_empty_zero_fr_tracks_ends() {
        let mut tracks = vec![flex_track(0.0, 0.0), flex_track(0.0, 0.0)];

        set_fr_value(false, &layout_data(), &mut tracks, 0.0, false);

        assert!(tracks.iter().all(|t| t.size == 0.0));
    }

    fn space_between_layout() -> LayoutData {
        LayoutData {
            align_items: AlignItems::Start,
            align_content: AlignContent::SpaceBetween,
            justify_items: JustifyItems::Start,
            justify_content: JustifyContent::SpaceBetween,
            padding_top: 0.0,
            padding_right: 0.0,
            padding_bottom: 0.0,
            padding_left: 0.0,
            row_gap: 4.0,
            column_gap: 4.0,
        }
    }

    #[test]
    fn test_a_fill_grid_child_takes_the_size_its_content_needs() {
        use crate::shapes::{GridDirection, Sizing};
        use crate::state::ShapesPool;

        let grid_id = Uuid::new_v4();
        let first_id = Uuid::new_v4();
        let second_id = Uuid::new_v4();
        let mut shapes = ShapesPool::new();
        shapes.initialize(10);
        for id in [first_id, second_id] {
            shapes.add_shape(id).set_selrect(0.0, 0.0, 60.0, 30.0);
        }
        let grid = shapes.add_shape(grid_id);
        grid.set_shape_type(Type::Frame(Frame::default()));
        grid.set_selrect(0.0, 0.0, 50.0, 100.0);
        grid.set_grid_layout_data(
            GridDirection::Row,
            5.0,
            9.0,
            AlignItems::Start,
            AlignContent::Start,
            JustifyItems::Start,
            JustifyContent::Start,
            3.0,
            6.0,
            3.0,
            6.0,
        );
        let flex = GridTrack {
            track_type: GridTrackType::Flex,
            value: 1.0,
        };
        grid.set_grid_columns(vec![flex.clone(), flex.clone(), flex.clone()]);
        grid.set_grid_rows(vec![flex]);
        let cell = |column: i32, shape: Option<Uuid>| GridCell {
            row: 1,
            row_span: 1,
            column,
            column_span: 1,
            align_self: None,
            justify_self: None,
            shape,
        };
        grid.set_grid_cells(vec![
            cell(1, None),
            cell(2, Some(first_id)),
            cell(3, Some(second_id)),
        ]);
        grid.set_flex_layout_child_data(
            0.0,
            0.0,
            0.0,
            0.0,
            Sizing::Fill,
            Sizing::Fix,
            None,
            None,
            None,
            None,
            None,
            false,
            None,
        );
        grid.add_child(first_id);
        grid.add_child(second_id);

        let grid = shapes.get(&grid_id).unwrap();
        // three equal columns as wide as the widest child, two gaps, two paddings
        let size = min_size(true, grid, &shapes, &FxHashMap::default());
        assert!(
            (size - (3.0 * 60.0 + 2.0 * 9.0 + 2.0 * 6.0)).abs() < 0.01,
            "{size}"
        );
    }

    #[test]
    fn test_init_tracks_sizes_percent_tracks_by_content_while_hugging() {
        let tracks = vec![GridTrack {
            track_type: GridTrackType::Percent,
            value: 50.0,
        }];
        let fixed = init_tracks(&tracks, 200.0, false);
        assert_eq!(fixed[0].size, 100.0);
        let hugging = init_tracks(&tracks, 200.0, true);
        assert!(hugging[0].track_type == GridTrackType::Auto);
        assert_eq!(hugging[0].size, MIN_SIZE);
    }

    #[test]
    fn test_cell_offset_places_the_margin_box() {
        assert_eq!(cell_offset(CellAlignment::Start, 30.0, 56.0, 5.0, 3.0), 5.0);
        assert_eq!(
            cell_offset(CellAlignment::Center, 30.0, 56.0, 5.0, 0.0),
            -10.5
        );
        assert_eq!(
            cell_offset(CellAlignment::Center, 100.0, 40.0, 7.0, 3.0),
            32.0
        );
        assert_eq!(cell_offset(CellAlignment::End, 100.0, 40.0, 7.0, 3.0), 57.0);
    }

    #[test]
    fn test_space_between_without_tracks_places_nothing() {
        let bounds = Bounds::new(
            Point::new(0.0, 0.0),
            Point::new(100.0, 0.0),
            Point::new(100.0, 100.0),
            Point::new(0.0, 100.0),
        );
        let mut tracks: Vec<TrackData> = vec![];
        assign_anchors(true, &space_between_layout(), &bounds, &mut tracks);
        assign_anchors(false, &space_between_layout(), &bounds, &mut tracks);
        assert!(tracks.is_empty());
    }

    #[test]
    fn test_space_between_with_one_track_starts_it_at_the_padding() {
        let bounds = Bounds::new(
            Point::new(0.0, 0.0),
            Point::new(100.0, 0.0),
            Point::new(100.0, 100.0),
            Point::new(0.0, 100.0),
        );
        let mut tracks = vec![TrackData {
            track_type: GridTrackType::Fixed,
            value: 30.0,
            size: 30.0,
            max_size: 30.0,
            anchor_start: Point::new(0.0, 0.0),
            anchor_end: Point::new(0.0, 0.0),
        }];
        assign_anchors(true, &space_between_layout(), &bounds, &mut tracks);
        assert!((tracks[0].anchor_start.x - 0.0).abs() < 0.01);
        assert!((tracks[0].anchor_end.x - 30.0).abs() < 0.01);
    }

    #[test]
    fn test_child_frame_aabb_in_a_skewed_frame() {
        // A frame skewed by a fill resize, far from the page origin.
        let frame = Bounds::new(
            Point::new(1000.0, 500.0),
            Point::new(1100.0, 500.0),
            Point::new(1150.0, 600.0),
            Point::new(1050.0, 600.0),
        );
        let hv = frame.hv(1.0);
        let vv = frame.vv(1.0);
        let at = |h: f32, v: f32| frame.nw + hv * h + vv * v;
        let child = Bounds::new(
            at(10.0, 20.0),
            at(30.0, 20.0),
            at(30.0, 40.0),
            at(10.0, 40.0),
        );

        let (h_min, v_min, width, height) = child_frame_aabb(&child, hv, vv);
        let corner = hv * h_min + vv * v_min;

        assert!(
            (corner.x - child.nw.x).abs() < 0.01,
            "{corner:?} != {:?}",
            child.nw
        );
        assert!(
            (corner.y - child.nw.y).abs() < 0.01,
            "{corner:?} != {:?}",
            child.nw
        );
        assert!((width - 20.0).abs() < 0.01, "width {width}");
        assert!((height - 20.0).abs() < 0.01, "height {height}");
    }
}
