use macros::{wasm_error, ToJs};

use crate::error::Error;
use crate::get_resources;
use crate::mem;
use crate::render::{release_font_caches, FontStore};
use crate::shapes::{FontFamily, FontStyle};
use crate::utils::uuid_from_u32_quartet;
use crate::with_state;

#[derive(Debug, PartialEq, Clone, Copy, ToJs)]
#[repr(u8)]
#[allow(dead_code)]
pub enum RawFontStyle {
    Normal = 0,
    Italic = 1,
}

impl From<u8> for RawFontStyle {
    fn from(value: u8) -> Self {
        unsafe { std::mem::transmute(value) }
    }
}

impl From<RawFontStyle> for FontStyle {
    fn from(value: RawFontStyle) -> Self {
        match value {
            RawFontStyle::Normal => FontStyle::Normal,
            RawFontStyle::Italic => FontStyle::Italic,
        }
    }
}

#[no_mangle]
#[wasm_error]
pub extern "C" fn store_font(
    a: u32,
    b: u32,
    c: u32,
    d: u32,
    weight: u32,
    style: u8,
    is_emoji: bool,
    is_fallback: bool,
) -> Result<()> {
    let id = uuid_from_u32_quartet(a, b, c, d);
    let font_bytes = mem::bytes();
    let font_style = RawFontStyle::from(style);

    let family = FontFamily::new(id, weight, font_style.into());
    let _ = get_resources()
        .fonts
        .add(family, &font_bytes, is_emoji, is_fallback);

    mem::free_bytes()?;
    Ok(())
}

#[no_mangle]
#[wasm_error]
pub extern "C" fn store_font_url(
    a: u32,
    b: u32,
    c: u32,
    d: u32,
    weight: u32,
    style: u8,
) -> Result<()> {
    let id = uuid_from_u32_quartet(a, b, c, d);
    let url_bytes = mem::bytes();
    let url = String::from_utf8(url_bytes)
        .map_err(|_| Error::CriticalError("Invalid UTF-8 in font source URL".to_string()))?;
    mem::free_bytes()?;

    let font_style = RawFontStyle::from(style);
    let family = FontFamily::new(id, weight, font_style.into());
    get_resources().fonts.set_source_url(&family.alias(), url);

    Ok(())
}

/// Resets the font store to its default state, dropping every font uploaded via
/// `store_font`. A headless host that reuses a single WASM instance across
/// requests must call this per render so fonts don't accumulate unbounded.
#[no_mangle]
#[wasm_error]
pub extern "C" fn clear_fonts() -> Result<()> {
    get_resources().fonts = FontStore::try_new()?;
    release_font_caches();
    Ok(())
}

/// Distinct font families used by the subtree, for on-demand provisioning by a
/// headless host. Buffer (LE): `[count u32]` then `count` ×
/// `[uuid 16B][weight u32][style u32]` (0=normal, 1=italic); uuid bytes match
/// the quartet `store_font` consumes.
#[no_mangle]
pub extern "C" fn get_fonts_for_shape(a: u32, b: u32, c: u32, d: u32) -> *mut u8 {
    let id = uuid_from_u32_quartet(a, b, c, d);
    let families = with_state!(state, { state.fonts_used_by_shape(&id) });

    let mut buf = Vec::with_capacity(4 + families.len() * 24);
    buf.extend_from_slice(&(families.len() as u32).to_le_bytes());
    for family in families {
        let id_bytes: [u8; 16] = family.id().into();
        buf.extend_from_slice(&id_bytes);
        buf.extend_from_slice(&family.weight().to_le_bytes());
        buf.extend_from_slice(&(family.style() as u32).to_le_bytes());
    }
    mem::write_bytes(buf)
}

#[no_mangle]
pub extern "C" fn is_font_uploaded(
    a: u32,
    b: u32,
    c: u32,
    d: u32,
    weight: u32,
    style: u8,
    is_emoji: bool,
) -> bool {
    let id = uuid_from_u32_quartet(a, b, c, d);
    let font_style = RawFontStyle::from(style);
    let family = FontFamily::new(id, weight, font_style.into());
    get_resources().fonts.has_family(&family, is_emoji)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::globals::TestRenderResourcesGuard;
    use crate::render::RenderResources;
    use crate::uuid::Uuid;
    use skia_safe as skia;
    use std::sync::atomic::{AtomicI32, Ordering};

    const FONT_BYTES: &[u8] = include_bytes!("../fonts/sourcesanspro-regular.ttf");

    /// Strong ref count of a typeface. skia-safe keeps its accessor private, so
    /// this reads `SkRefCntBase::fRefCnt`, stored right after the vtable pointer.
    fn typeface_ref_count(typeface: &skia::Typeface) -> i32 {
        unsafe {
            let ptr: *const u8 = std::mem::transmute_copy(typeface);
            let count = ptr.add(std::mem::size_of::<usize>()) as *const AtomicI32;
            (*count).load(Ordering::SeqCst)
        }
    }

    #[test]
    fn clear_fonts_releases_typefaces_held_by_glyph_cache() {
        let mut resources = RenderResources::try_new_headless().expect("render resources");
        let _guard = TestRenderResourcesGuard::install(&mut resources);

        let family = FontFamily::new(Uuid::new_v4(), 400, FontStyle::Normal);
        get_resources()
            .fonts
            .add(family, FONT_BYTES, false, false)
            .expect("store font");
        let typeface = get_resources()
            .fonts
            .font_provider()
            .match_family_style(family.alias().as_str(), skia::FontStyle::default())
            .expect("stored typeface");

        // Guards the raw read above: one more handle must add exactly one ref.
        let base = typeface_ref_count(&typeface);
        let extra = typeface.clone();
        assert_eq!(typeface_ref_count(&typeface), base + 1);
        drop(extra);
        assert_eq!(typeface_ref_count(&typeface), base);

        // Drawing text makes the glyph cache create a strike for the typeface.
        let mut surface = skia::surfaces::raster_n32_premul((64, 64)).expect("surface");
        let font = skia::Font::new(typeface.clone(), 24.0);
        surface
            .canvas()
            .draw_str("Ag", (4, 40), &font, &skia::Paint::default());
        drop(font);
        drop(surface);

        clear_fonts();

        assert_eq!(
            typeface_ref_count(&typeface),
            1,
            "only the test should hold the typeface"
        );
    }

    /// Strong ref count of font data. `SkData` is an `SkNVRefCnt`: no vtable, so
    /// `fRefCnt` is its first field.
    fn data_ref_count(data: &skia::Data) -> i32 {
        unsafe {
            let ptr: *const AtomicI32 = std::mem::transmute_copy(data);
            (*ptr).load(Ordering::SeqCst)
        }
    }

    #[test]
    fn clear_fonts_releases_font_data_held_by_harfbuzz_cache() {
        let mut resources = RenderResources::try_new_headless().expect("render resources");
        let _guard = TestRenderResourcesGuard::install(&mut resources);

        let data = skia::Data::new_copy(FONT_BYTES);

        // Guards the raw read above: one more handle must add exactly one ref.
        assert_eq!(data_ref_count(&data), 1);
        let extra = data.clone();
        assert_eq!(data_ref_count(&data), 2);
        drop(extra);

        let family = FontFamily::new(Uuid::new_v4(), 400, FontStyle::Normal);
        get_resources()
            .fonts
            .add_data(family, data.clone(), false, false)
            .expect("store font");

        // Laying out a paragraph makes HarfBuzz cache a face over the font data.
        let mut text_style = skia::textlayout::TextStyle::new();
        text_style.set_font_families(&[family.alias()]);
        text_style.set_font_size(24.0);
        let mut paragraph_style = skia::textlayout::ParagraphStyle::new();
        paragraph_style.set_text_style(&text_style);
        let mut builder = skia::textlayout::ParagraphBuilder::new(
            &paragraph_style,
            get_resources().fonts.font_collection(),
        );
        builder.add_text("Ag");
        let mut paragraph = builder.build();
        paragraph.layout(200.0);
        drop(paragraph);
        drop(builder);

        clear_fonts();

        assert_eq!(
            data_ref_count(&data),
            1,
            "only the test should hold the font data"
        );
    }
}
