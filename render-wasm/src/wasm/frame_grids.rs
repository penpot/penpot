use macros::{wasm_error, ToJs};

use crate::error::{Error, Result};
use crate::globals::get_render_state;
use crate::mem;
use crate::shapes::{Color, FrameGrid, FrameGridAlign, FrameGridKind};
use crate::uuid::Uuid;
use crate::{with_current_shape_mut, with_state};

#[repr(u8)]
#[derive(Debug, Clone, PartialEq, Copy, ToJs)]
pub enum RawFrameGridKind {
    Square = 0,
    Column = 1,
    Row = 2,
}

impl From<u32> for RawFrameGridKind {
    fn from(value: u32) -> Self {
        match value {
            1 => RawFrameGridKind::Column,
            2 => RawFrameGridKind::Row,
            _ => RawFrameGridKind::Square,
        }
    }
}

impl From<RawFrameGridKind> for FrameGridKind {
    fn from(value: RawFrameGridKind) -> Self {
        match value {
            RawFrameGridKind::Square => FrameGridKind::Square,
            RawFrameGridKind::Column => FrameGridKind::Column,
            RawFrameGridKind::Row => FrameGridKind::Row,
        }
    }
}

#[repr(u8)]
#[derive(Debug, Clone, PartialEq, Copy, ToJs)]
pub enum RawFrameGridAlign {
    Stretch = 0,
    Start = 1,
    Center = 2,
    End = 3,
}

impl From<u32> for RawFrameGridAlign {
    fn from(value: u32) -> Self {
        match value {
            0 => RawFrameGridAlign::Stretch,
            2 => RawFrameGridAlign::Center,
            3 => RawFrameGridAlign::End,
            _ => RawFrameGridAlign::Start,
        }
    }
}

impl From<RawFrameGridAlign> for FrameGridAlign {
    fn from(value: RawFrameGridAlign) -> Self {
        match value {
            RawFrameGridAlign::Stretch => FrameGridAlign::Stretch,
            RawFrameGridAlign::Start => FrameGridAlign::Start,
            RawFrameGridAlign::Center => FrameGridAlign::Center,
            RawFrameGridAlign::End => FrameGridAlign::End,
        }
    }
}

const RAW_FRAME_GRID_SIZE: usize = std::mem::size_of::<RawFrameGrid>();

/// Flat, FFI-friendly representation of a board grid.
///
/// The layout uses only 32-bit fields so it can be written from ClojureScript
/// straight into the `HEAPU32`/`HEAPF32` views. `color` is argb. `size` and
/// `item_length` are `NaN` when they are not set.
#[repr(C)]
#[repr(align(4))]
#[derive(Debug, Clone, Copy)]
struct RawFrameGrid {
    kind: u32,
    color: u32,
    size: f32,
    item_length: f32,
    margin: f32,
    gutter: f32,
    align: u32,
}

impl From<[u8; RAW_FRAME_GRID_SIZE]> for RawFrameGrid {
    fn from(bytes: [u8; RAW_FRAME_GRID_SIZE]) -> Self {
        unsafe { std::mem::transmute(bytes) }
    }
}

/// An optional number: `NaN` stands for "not set".
fn optional(value: f32) -> Option<f32> {
    Some(value).filter(|value| !value.is_nan())
}

impl From<RawFrameGrid> for FrameGrid {
    fn from(value: RawFrameGrid) -> Self {
        FrameGrid {
            kind: RawFrameGridKind::from(value.kind).into(),
            color: Color::new(value.color),
            size: optional(value.size),
            item_length: optional(value.item_length),
            margin: value.margin,
            gutter: value.gutter,
            align: RawFrameGridAlign::from(value.align).into(),
        }
    }
}

/// Reads the displayed grids of a board: a 4-byte header holding the number
/// of grids, then that many `RawFrameGrid`s.
fn read_frame_grids(bytes: &[u8]) -> Result<Vec<FrameGrid>> {
    let invalid = || Error::CriticalError("Invalid frame grid data".to_string());

    let (header, body) = bytes.split_first_chunk::<4>().ok_or_else(invalid)?;
    let count = u32::from_le_bytes(*header) as usize;
    let chunks = body.as_chunks::<RAW_FRAME_GRID_SIZE>().0;
    if chunks.len() < count {
        return Err(invalid());
    }

    Ok(chunks
        .iter()
        .take(count)
        .map(|bytes| RawFrameGrid::from(*bytes).into())
        .collect())
}

/// Replaces the displayed grids of the current shape (a board) and touches
/// it, so the tiles under it are drawn again.
#[no_mangle]
#[wasm_error]
pub extern "C" fn set_shape_grids() -> Result<()> {
    let grids = read_frame_grids(&mem::bytes())?;

    with_current_shape_mut!(state, |shape: &mut Shape| {
        shape.set_frame_grids(grids);
    });

    Ok(())
}

/// Shows or hides every board grid (the "display guides" setting).
///
/// The grids are drawn into the tiles, so this drops the cached tiles of the
/// boards that have grids. The caller requests the render that draws them
/// again.
#[no_mangle]
#[wasm_error]
pub extern "C" fn set_frame_grids_visible(visible: u32) -> Result<()> {
    let visible = visible != 0;
    let render_state = get_render_state();
    if render_state.show_frame_grids == visible {
        return Ok(());
    }
    render_state.show_frame_grids = visible;

    with_state!(state, {
        // A user toggle, not a render, so one walk over the pool is fine.
        let boards: Vec<Uuid> = state
            .shapes
            .iter()
            .filter(|shape| !shape.deleted() && !shape.frame_grids().is_empty())
            .map(|shape| shape.id)
            .collect();
        render_state.update_tiles_shapes(&boards, &state.shapes)?;
    });

    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    const NONE: f32 = f32::NAN;

    /// The words of one grid, in the order the frontend writes them.
    fn grid(
        kind: u32,
        color: u32,
        size: f32,
        item_length: f32,
        margin: f32,
        gutter: f32,
        align: u32,
    ) -> Vec<u32> {
        vec![
            kind,
            color,
            size.to_bits(),
            item_length.to_bits(),
            margin.to_bits(),
            gutter.to_bits(),
            align,
        ]
    }

    fn buffer(grids: &[Vec<u32>]) -> Vec<u8> {
        let mut words = vec![grids.len() as u32];
        words.extend(grids.iter().flatten());
        words.iter().flat_map(|word| word.to_le_bytes()).collect()
    }

    #[test]
    fn reads_the_grids_of_a_board() {
        let bytes = buffer(&[
            grid(0, 0x80ff0000, 8.0, NONE, 0.0, 0.0, 1),
            grid(1, 0x1a00ff00, 12.0, NONE, 20.0, 16.0, 0),
        ]);

        assert_eq!(
            read_frame_grids(&bytes).unwrap(),
            vec![
                FrameGrid {
                    kind: FrameGridKind::Square,
                    color: Color::new(0x80ff0000),
                    size: Some(8.0),
                    item_length: None,
                    margin: 0.0,
                    gutter: 0.0,
                    align: FrameGridAlign::Start,
                },
                FrameGrid {
                    kind: FrameGridKind::Column,
                    color: Color::new(0x1a00ff00),
                    size: Some(12.0),
                    item_length: None,
                    margin: 20.0,
                    gutter: 16.0,
                    align: FrameGridAlign::Stretch,
                },
            ]
        );
    }

    #[test]
    fn reads_a_row_grid_with_a_track_length_and_no_count() {
        let bytes = buffer(&[grid(2, 0xff000000, NONE, 40.0, 0.0, 4.0, 3)]);

        let grid = read_frame_grids(&bytes).unwrap()[0];

        assert_eq!(grid.kind, FrameGridKind::Row);
        assert_eq!(grid.size, None);
        assert_eq!(grid.item_length, Some(40.0));
        assert_eq!(grid.align, FrameGridAlign::End);
    }

    #[test]
    fn reads_every_alignment() {
        let aligns = [
            (0, FrameGridAlign::Stretch),
            (1, FrameGridAlign::Start),
            (2, FrameGridAlign::Center),
            (3, FrameGridAlign::End),
        ];

        for (raw, expected) in aligns {
            let bytes = buffer(&[grid(1, 0xff000000, 4.0, NONE, 0.0, 0.0, raw)]);

            assert_eq!(read_frame_grids(&bytes).unwrap()[0].align, expected);
        }
    }

    #[test]
    fn a_buffer_without_grids_reads_as_no_grids() {
        assert!(read_frame_grids(&buffer(&[])).unwrap().is_empty());
    }

    #[test]
    fn a_grid_is_seven_words() {
        assert_eq!(RAW_FRAME_GRID_SIZE, 7 * 4);
    }

    #[test]
    fn a_truncated_buffer_is_an_error() {
        let mut bytes = buffer(&[grid(1, 0xff000000, 4.0, NONE, 0.0, 0.0, 0)]);
        bytes.truncate(bytes.len() - 4);

        assert!(read_frame_grids(&bytes).is_err());
        assert!(read_frame_grids(&[]).is_err());
    }
}
