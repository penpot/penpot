use super::Color;
use super::Corners;
use super::Layout;

#[derive(Debug, Clone, PartialEq, Default)]
pub struct Frame {
    pub corners: Option<Corners>,
    pub layout: Option<Layout>,
    pub grids: Vec<FrameGrid>,
}

#[derive(Debug, Clone, Copy, PartialEq)]
pub enum FrameGridKind {
    Square,
    Column,
    Row,
}

#[derive(Debug, Clone, Copy, PartialEq)]
pub enum FrameGridAlign {
    Stretch,
    /// `left` for columns, `top` for rows.
    Start,
    Center,
    /// `right` for columns, `bottom` for rows.
    End,
}

#[derive(Debug, Clone, Copy, PartialEq)]
pub struct FrameGrid {
    pub kind: FrameGridKind,
    pub color: Color,
    /// Square: cell size. Column/row: number of tracks. When `None`, it is
    /// the number of tracks of `item_length` that fit in the board.
    pub size: Option<f32>,
    /// Column/row: length of a track. When `None`, it is derived from `size`.
    /// Both may be set: the tracks then keep their length and `align` places
    /// them.
    pub item_length: Option<f32>,
    pub margin: f32,
    pub gutter: f32,
    pub align: FrameGridAlign,
}
