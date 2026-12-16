use macros::{wasm_error, ToJs};

use super::{fills::RawFillData, fonts::RawFontStyle};

use crate::globals::{get_render_state, has_render_state};
use crate::mem::{self, SerializableResult};
use crate::shapes::{
    self, GrowType, ListStyleType, Path, Shape, TextAlign, TextDecoration, TextDirection,
    TextTransform, TextWarp, Type,
};
use crate::state::State;
use crate::utils::{uuid_from_u32, uuid_from_u32_quartet};
use crate::uuid::Uuid;
use crate::{with_current_shape, with_current_shape_mut, with_state};

use crate::error::Error;

pub mod helpers;

const RAW_SPAN_DATA_SIZE: usize = std::mem::size_of::<RawTextSpan>();
const RAW_PARAGRAPH_DATA_SIZE: usize = std::mem::size_of::<RawParagraphData>();

const MAX_TEXT_FILLS: usize = 8;

#[derive(Debug, PartialEq, Clone, Copy, ToJs)]
#[repr(u8)]
pub enum RawTextAlign {
    Left = 0,
    Center = 1,
    Right = 2,
    Justify = 3,
}

impl From<RawTextAlign> for TextAlign {
    fn from(value: RawTextAlign) -> Self {
        match value {
            RawTextAlign::Left => TextAlign::Left,
            RawTextAlign::Center => TextAlign::Center,
            RawTextAlign::Right => TextAlign::Right,
            RawTextAlign::Justify => TextAlign::Justify,
        }
    }
}

#[derive(Debug, PartialEq, Clone, Copy, ToJs)]
#[repr(u8)]
pub enum RawTextDirection {
    Ltr = 0,
    Rtl = 1,
}

impl From<RawTextDirection> for TextDirection {
    fn from(value: RawTextDirection) -> Self {
        match value {
            RawTextDirection::Ltr => TextDirection::LTR,
            RawTextDirection::Rtl => TextDirection::RTL,
        }
    }
}

#[derive(Debug, PartialEq, Clone, Copy, ToJs)]
#[repr(u8)]
pub enum RawTextDecoration {
    None = 0,
    Underline = 1,
    LineThrough = 2,
    Overline = 3,
}

impl From<RawTextDecoration> for Option<TextDecoration> {
    fn from(value: RawTextDecoration) -> Self {
        match value {
            RawTextDecoration::None => None,
            RawTextDecoration::Underline => Some(TextDecoration::UNDERLINE),
            RawTextDecoration::LineThrough => Some(TextDecoration::LINE_THROUGH),
            RawTextDecoration::Overline => Some(TextDecoration::OVERLINE),
        }
    }
}

#[derive(Debug, PartialEq, Clone, Copy, ToJs)]
#[repr(u8)]
pub enum RawTextTransform {
    None = 0,
    Uppercase = 1,
    Lowercase = 2,
    Capitalize = 3,
}

impl From<RawTextTransform> for Option<TextTransform> {
    fn from(value: RawTextTransform) -> Self {
        match value {
            RawTextTransform::None => None,
            RawTextTransform::Uppercase => Some(TextTransform::Uppercase),
            RawTextTransform::Lowercase => Some(TextTransform::Lowercase),
            RawTextTransform::Capitalize => Some(TextTransform::Capitalize),
        }
    }
}

#[derive(Debug, PartialEq, Clone, Copy, ToJs)]
#[repr(u8)]
pub enum RawListStyleType {
    None = 0,
    Disc = 1,
}

impl From<RawListStyleType> for ListStyleType {
    fn from(value: RawListStyleType) -> Self {
        match value {
            RawListStyleType::None => ListStyleType::None,
            RawListStyleType::Disc => ListStyleType::Disc,
        }
    }
}

impl From<ListStyleType> for RawListStyleType {
    fn from(value: ListStyleType) -> Self {
        match value {
            ListStyleType::None => RawListStyleType::None,
            ListStyleType::Disc => RawListStyleType::Disc,
        }
    }
}

#[repr(C)]
#[repr(align(4))]
#[derive(Debug, Clone, Copy)]
pub struct RawParagraphData {
    span_count: u32,
    text_align: RawTextAlign,
    text_direction: RawTextDirection,
    text_decoration: RawTextDecoration,
    text_transform: RawTextTransform,
    line_height: f32,
    letter_spacing: f32,
    list_style_type: RawListStyleType,
    _padding: [u8; 3],
}

impl From<[u8; RAW_PARAGRAPH_DATA_SIZE]> for RawParagraphData {
    fn from(bytes: [u8; RAW_PARAGRAPH_DATA_SIZE]) -> Self {
        unsafe { std::mem::transmute(bytes) }
    }
}

impl TryFrom<&[u8]> for RawParagraphData {
    type Error = String;
    fn try_from(bytes: &[u8]) -> Result<Self, Self::Error> {
        let data: [u8; RAW_PARAGRAPH_DATA_SIZE] = bytes
            .get(0..RAW_PARAGRAPH_DATA_SIZE)
            .and_then(|slice| slice.try_into().ok())
            .ok_or("Invalid paragraph data".to_string())?;
        Ok(RawParagraphData::from(data))
    }
}

#[repr(C)]
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct RawTextSpan {
    font_style: RawFontStyle,
    text_decoration: RawTextDecoration,
    text_transform: RawTextTransform,
    text_direction: RawTextDirection,
    font_size: f32,
    line_height: f32,
    letter_spacing: f32,
    font_weight: i32,
    font_id: [u32; 4],
    font_family: [u8; 4],
    font_variant_id: [u32; 4], // TODO: maybe add RawUUID type
    text_length: u32,
    fill_count: u32,
    fills: [RawFillData; MAX_TEXT_FILLS],
}

impl From<[u8; RAW_SPAN_DATA_SIZE]> for RawTextSpan {
    fn from(bytes: [u8; RAW_SPAN_DATA_SIZE]) -> Self {
        unsafe { std::mem::transmute(bytes) }
    }
}

impl TryFrom<&[u8]> for RawTextSpan {
    type Error = String;
    fn try_from(bytes: &[u8]) -> Result<Self, Self::Error> {
        let data: [u8; RAW_SPAN_DATA_SIZE] = bytes
            .get(0..RAW_SPAN_DATA_SIZE)
            .and_then(|slice| slice.try_into().ok())
            .ok_or("Invalid text span data".to_string())?;
        Ok(RawTextSpan::from(data))
    }
}

impl From<RawTextSpan> for shapes::TextSpan {
    fn from(value: RawTextSpan) -> Self {
        let text = String::default();

        let font_family = shapes::FontFamily::new(
            uuid_from_u32(value.font_id),
            value.font_weight as u32,
            value.font_style.into(),
        );

        let fills = value
            .fills
            .into_iter()
            .take(value.fill_count as usize)
            .map(|fill| fill.into())
            .collect();

        Self::new(
            text,
            font_family,
            value.font_size,
            value.line_height,
            value.letter_spacing,
            value.text_decoration.into(),
            value.text_transform.into(),
            value.text_direction.into(),
            value.font_weight,
            uuid_from_u32(value.font_variant_id),
            fills,
        )
    }
}

#[repr(C)]
#[derive(Debug, Clone)]
pub struct RawParagraph {
    attrs: RawParagraphData,
    spans: Vec<RawTextSpan>,
    text_buffer: Vec<u8>,
}

impl TryFrom<&Vec<u8>> for RawParagraph {
    // TODO: use a proper error type
    type Error = String;

    fn try_from(bytes: &Vec<u8>) -> Result<Self, Self::Error> {
        let attrs = RawParagraphData::try_from(&bytes[..RAW_PARAGRAPH_DATA_SIZE])?;
        let mut offset = RAW_PARAGRAPH_DATA_SIZE;
        let mut raw_text_spans: Vec<RawTextSpan> = Vec::new();

        for _ in 0..attrs.span_count {
            let text_span = RawTextSpan::try_from(&bytes[offset..(offset + RAW_SPAN_DATA_SIZE)])?;
            offset += RAW_SPAN_DATA_SIZE;
            raw_text_spans.push(text_span);
        }

        let text_buffer = &bytes[offset..];

        Ok(Self {
            attrs,
            spans: raw_text_spans,
            text_buffer: text_buffer.to_vec(),
        })
    }
}

impl From<RawParagraph> for shapes::Paragraph {
    fn from(value: RawParagraph) -> Self {
        let mut spans = vec![];

        let mut offset = 0;
        for raw_span in value.spans.into_iter() {
            let delta = raw_span.text_length as usize;
            let text_buffer = &value.text_buffer[offset..offset + delta];

            let mut span = shapes::TextSpan::from(raw_span);
            if !text_buffer.is_empty() {
                span.set_text(String::from_utf8_lossy(text_buffer).to_string());
            }

            spans.push(span);
            offset += delta;
        }

        shapes::Paragraph::new(
            value.attrs.text_align.into(),
            value.attrs.text_direction.into(),
            value.attrs.text_decoration.into(),
            value.attrs.text_transform.into(),
            value.attrs.line_height,
            value.attrs.letter_spacing,
            spans,
        )
        .with_list_style_type(value.attrs.list_style_type.into())
    }
}

#[derive(Debug, PartialEq, Clone, Copy, ToJs)]
#[repr(u8)]
#[allow(dead_code)]
pub enum RawGrowType {
    Fixed = 0,
    AutoWidth = 1,
    AutoHeight = 2,
}

impl From<u8> for RawGrowType {
    fn from(value: u8) -> Self {
        unsafe { std::mem::transmute(value) }
    }
}

impl From<RawGrowType> for GrowType {
    fn from(value: RawGrowType) -> Self {
        match value {
            RawGrowType::Fixed => GrowType::Fixed,
            RawGrowType::AutoWidth => GrowType::AutoWidth,
            RawGrowType::AutoHeight => GrowType::AutoHeight,
        }
    }
}

#[no_mangle]
pub extern "C" fn clear_shape_text() {
    with_current_shape_mut!(state, |shape: &mut Shape| {
        shape.clear_text();
    });
}

#[no_mangle]
#[wasm_error]
pub extern "C" fn set_shape_text_content() -> crate::error::Result<()> {
    let bytes = mem::bytes();
    let raw_text_data = RawParagraph::try_from(&bytes)
        .map_err(|_| Error::CriticalError("Invalid text data".to_string()))?;

    with_current_shape_mut!(state, |shape: &mut Shape| {
        shape.add_paragraph(raw_text_data.into()).map_err(|_| {
            Error::RecoverableError(format!(
                "Error with set_shape_text_content on {:?}",
                shape.id
            ))
        })?;
    });

    mem::free_bytes()?;
    Ok(())
}

#[no_mangle]
pub extern "C" fn set_shape_grow_type(grow_type: u8) {
    let grow_type = RawGrowType::from(grow_type);
    with_current_shape_mut!(state, |shape: &mut Shape| {
        if let Type::Text(text_content) = &mut shape.shape_type {
            text_content.set_grow_type(GrowType::from(grow_type));
        }
        // Don't throw error if the object is not text.
        // On swap component opperations is convenient.
    });
}

/// Lays the current text shape on the curve uploaded with
/// `start_shape_path_buffer` / `set_shape_path_chunk_buffer`, or with
/// `envelope` stretches it between the curve's edges. The curve is in the
/// text's unrotated selrect space.
#[no_mangle]
#[wasm_error]
pub extern "C" fn set_shape_text_path(
    start_offset: f32,
    flip: bool,
    envelope: bool,
) -> crate::error::Result<()> {
    let curve = Path::new(super::paths::take_path_upload_segments()?);
    with_current_shape_mut!(state, |shape: &mut Shape| {
        let warp = if envelope {
            TextWarp::new_envelope(curve)
        } else {
            Some(TextWarp::new_path(curve, start_offset, flip))
        };
        shape.set_text_warp(warp);
    });
    Ok(())
}

#[no_mangle]
pub extern "C" fn clear_shape_text_path() {
    with_current_shape_mut!(state, |shape: &mut Shape| {
        shape.set_text_warp(None);
    });
}

/// Bounds of the bent glyphs of the current text, relative to its selrect
/// origin and unrotated: `[x, y, width, height]` as f32. NULL when the text
/// is not warped.
#[no_mangle]
pub extern "C" fn get_text_warp_bounds() -> *mut u8 {
    let mut ptr = std::ptr::null_mut();

    with_current_shape!(state, |shape: &Shape| {
        if let Type::Text(content) = &shape.shape_type {
            if content.warp().is_some() {
                let selrect = shape.selrect();
                let rect = content.calculate_bounds(shape, false).to_rect();
                let mut bytes = Vec::with_capacity(16);
                bytes.extend_from_slice(&(rect.x() - selrect.x()).to_le_bytes());
                bytes.extend_from_slice(&(rect.y() - selrect.y()).to_le_bytes());
                bytes.extend_from_slice(&rect.width().to_le_bytes());
                bytes.extend_from_slice(&rect.height().to_le_bytes());
                ptr = mem::write_bytes(bytes);
            }
        }
    });

    ptr
}

#[no_mangle]
pub extern "C" fn get_text_dimensions() -> *mut u8 {
    let mut ptr = std::ptr::null_mut();

    with_current_shape_mut!(state, |shape: &mut Shape| {
        if let Type::Text(content) = &mut shape.shape_type {
            // Always layout: dimensions must update for off-screen edits
            // (design panel, library sync). Paint LOD is a separate path.
            let text_content_size = content.update_layout(shape.selrect);

            // Sacar de aqui x, y, width, height
            let rect = content.content_rect(&shape.selrect, shape.vertical_align);

            let mut bytes = vec![0; 20];
            bytes[0..4].clone_from_slice(&text_content_size.width.to_le_bytes());
            bytes[4..8].clone_from_slice(&text_content_size.height.to_le_bytes());
            bytes[8..12].clone_from_slice(&text_content_size.max_width.to_le_bytes());

            // veamos
            bytes[12..16].clone_from_slice(&rect.x().to_le_bytes());
            bytes[16..20].clone_from_slice(&rect.y().to_le_bytes());

            ptr = mem::write_bytes(bytes)
        }
    });

    // FIXME: I think it should be better if instead of returning
    // a NULL ptr we failed gracefully.
    ptr
}

#[no_mangle]
pub extern "C" fn intersect_position_in_shape(
    a: u32,
    b: u32,
    c: u32,
    d: u32,
    x_pos: f32,
    y_pos: f32,
) -> bool {
    with_state!(state, {
        let id = uuid_from_u32_quartet(a, b, c, d);
        let Some(shape) = state.shapes.get(&id) else {
            return false;
        };
        if let Type::Text(content) = &shape.shape_type {
            return content.intersect_position_in_text(shape, x_pos, y_pos);
        }
    });
    false
}

/// Text box meets the current view (plus one tile margin). Export and a
/// missing render state keep the old eager behavior.
fn text_in_view(shape: &Shape) -> bool {
    if !has_render_state() {
        return true;
    }
    let render_state = get_render_state();
    if render_state.export_context.is_some() {
        return true;
    }
    if !matches!(shape.shape_type, Type::Text(_)) || shape.hidden || shape.deleted() {
        return false;
    }
    let mut area = render_state.viewbox.area;
    let margin = crate::tiles::TILE_SIZE / render_state.get_scale().max(0.01);
    area.outset((margin, margin));
    area.intersects(shape.selrect)
}

/// Returns true when Skia layout actually ran.
fn update_text_layout(shape: &mut Shape, force: bool) -> bool {
    // Layout even under the glyph floor so overview marks can use real metrics.
    let lay_out = text_in_view(shape);
    update_text_layout_when(shape, force, lay_out)
}

/// A text out of view skips the Skia layout but still takes its batch
/// fills and strokes, or a viewport that never reaches it would drop them.
fn update_text_layout_when(shape: &mut Shape, force: bool, lay_out: bool) -> bool {
    shape.apply_deferred_batch_paint();
    if let Type::Text(text_content) = &mut shape.shape_type {
        if force {
            text_content.force_next_layout_update();
        }
        if !lay_out {
            return false;
        }
        text_content.update_layout(shape.selrect);
        shape.invalidate_extrect();
        return true;
    }
    false
}

/// Lay out every text in the current view, including bodies under the glyph
/// floor. Overview marks need those paragraphs; without them the tile paints
/// real glyphs instead.
pub(crate) fn layout_texts_in_view(state: &mut State) {
    if !has_render_state() {
        return;
    }
    let ids: Vec<Uuid> = {
        let render_state = get_render_state();
        if render_state.export_context.is_some() {
            return;
        }
        let mut area = render_state.viewbox.area;
        let margin = crate::tiles::TILE_SIZE / render_state.get_scale().max(0.01);
        area.outset((margin, margin));
        state
            .shapes
            .iter()
            .filter_map(|shape| {
                if shape.id.is_nil() || shape.hidden || shape.deleted() {
                    return None;
                }
                let Type::Text(content) = &shape.shape_type else {
                    return None;
                };
                if !area.intersects(shape.selrect) {
                    return None;
                }
                if content.has_usable_paint_layout(shape) {
                    return None;
                }
                Some(shape.id)
            })
            .collect()
    };

    for id in ids {
        let Some(shape) = state.shapes.get_mut(&id) else {
            continue;
        };
        if let Type::Text(content) = &mut shape.shape_type {
            content.update_layout(shape.selrect);
            shape.apply_deferred_batch_paint();
            shape.invalidate_extrect();
        }
        state.touch_shape(id);
    }
}

#[no_mangle]
pub extern "C" fn update_shape_text_layout() {
    with_current_shape_mut!(state, |shape: &mut Shape| {
        update_text_layout(shape, false);
    });
}

#[no_mangle]
pub extern "C" fn update_shape_text_layout_for(a: u32, b: u32, c: u32, d: u32) {
    with_state!(state, {
        let shape_id = uuid_from_u32_quartet(a, b, c, d);
        let laid_out = state
            .shapes
            .get_mut(&shape_id)
            .is_some_and(|shape| update_text_layout(shape, false));
        if laid_out {
            state.touch_shape(shape_id);
        }
    });
}

#[no_mangle]
pub extern "C" fn force_update_shape_text_layout_for(a: u32, b: u32, c: u32, d: u32) {
    with_state!(state, {
        let shape_id = uuid_from_u32_quartet(a, b, c, d);
        let laid_out = state
            .shapes
            .get_mut(&shape_id)
            .is_some_and(|shape| update_text_layout(shape, true));
        if laid_out {
            state.touch_shape(shape_id);
        }
    });
}

const RAW_POSITION_DATA_SIZE: usize = size_of::<shapes::PositionData>();

impl From<[u8; RAW_POSITION_DATA_SIZE]> for shapes::PositionData {
    fn from(bytes: [u8; RAW_POSITION_DATA_SIZE]) -> Self {
        unsafe { std::mem::transmute(bytes) }
    }
}

impl From<shapes::PositionData> for [u8; RAW_POSITION_DATA_SIZE] {
    fn from(value: shapes::PositionData) -> Self {
        unsafe { std::mem::transmute(value) }
    }
}

impl SerializableResult for shapes::PositionData {
    type BytesType = [u8; RAW_POSITION_DATA_SIZE];

    // The generic trait doesn't know the size of the array. This is why the
    // clone needs to be here even if it could be generic.
    fn clone_to_slice(&self, slice: &mut [u8]) {
        let bytes = Self::BytesType::from(*self);
        slice.clone_from_slice(&bytes);
    }
}

#[no_mangle]
pub extern "C" fn calculate_position_data() -> *mut u8 {
    let mut result = Vec::<shapes::PositionData>::default();
    with_current_shape!(state, |shape: &Shape| {
        if let Type::Text(text_content) = &shape.shape_type {
            result = shapes::calculate_position_data(shape, text_content, false);
        }
    });
    mem::write_vec(result)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::shapes::{Stroke, StrokeStyle, TextContent};
    use skia_safe::Rect;

    #[test]
    fn a_text_out_of_view_keeps_its_batch_strokes() {
        let mut shape = Shape::new(Uuid::new_v4());
        let selrect = Rect::from_xywh(1590.0, 633.0, 196.0, 146.0);
        shape.set_shape_type(Type::Text(TextContent::new(selrect, GrowType::Fixed)));
        shape.set_deferred_batch_strokes(vec![Stroke::new_center_stroke(
            1.0,
            StrokeStyle::Solid,
            None,
            None,
            None,
            None,
        )]);

        assert!(!update_text_layout_when(&mut shape, false, false));
        assert!(shape.has_visible_strokes());
    }
}
