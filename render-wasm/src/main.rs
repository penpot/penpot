#[cfg(target_arch = "wasm32")]
mod emscripten;
mod error;
mod globals;
mod math;
mod mem;
mod performance;
mod render;
mod shapes;
mod state;
mod tiles;
mod ui;
mod utils;
mod uuid;
mod view;
mod wapi;
mod wasm;

use std::collections::HashMap;

#[allow(unused_imports)]
use crate::error::{Error, Result};
use crate::render::raster::RasterFormat;
use crate::render::{FrameType, RenderFlag};

use globals::{
    get_design_state, get_gpu_state, get_render_state, get_resources, has_render_resources,
    has_render_state,
};

use macros::wasm_error;
use math::{Bounds, Matrix};
use mem::SerializableResult;
use shapes::{StructureEntry, StructureEntryType, TransformEntry};
use skia_safe as skia;
use utils::uuid_from_u32_quartet;
use uuid::Uuid;

#[no_mangle]
#[wasm_error]
pub extern "C" fn set_browser(browser: u8) -> Result<()> {
    with_state!(state, {
        state.set_browser(browser);
    });
    Ok(())
}

#[no_mangle]
#[wasm_error]
pub extern "C" fn set_render_options(debug: u32, dpr: f32) -> Result<()> {
    let render_state = get_render_state();
    render_state.set_debug_flags(debug);
    render_state.set_dpr(dpr)?;
    Ok(())
}

#[no_mangle]
#[wasm_error]
pub extern "C" fn set_canvas_background(raw_color: u32) -> Result<()> {
    with_state!(state, {
        let color = skia::Color::new(raw_color);
        state.set_background_color(color);
        state.rebuild_tiles_shallow();
    });

    Ok(())
}

#[no_mangle]
#[wasm_error]
pub extern "C" fn render(timestamp: i32, flags: u8) -> Result<FrameType> {
    with_state!(state, {
        let render_state = get_render_state();
        state.rebuild_touched_tiles();
        // Drain the throttled modifier-tile invalidation accumulated
        // since the previous rAF. set_modifiers skips this work during
        // interactive_transform; we do it once here, with the current
        // modifier set, so the cost is paid once per rAF rather than
        // once per pointer move.
        if render_state.options.is_interactive_transform() {
            // Collect into an owned Vec to release the immutable borrow on
            // `state.shapes` before the mutable `rebuild_modifier_tiles` call.
            let ids = state.shapes.modifier_ids().to_vec();
            if !ids.is_empty() {
                state.rebuild_modifier_tiles(&ids)?;
            }
        }
        let is_partial = flags & RenderFlag::Partial as u8 == RenderFlag::Partial as u8;
        if flags & RenderFlag::SyncTiles as u8 != 0 {
            render_state.preserve_target_during_render = true;
        }
        let frame_type = if is_partial && !render_state.preserve_target_during_render {
            state
                .continue_render_loop(timestamp)
                .map_err(|_| Error::RecoverableError("Error rendering".to_string()))?
        } else {
            state
                .start_render_loop(timestamp)
                .map_err(|_| Error::RecoverableError("Error rendering".to_string()))?
        };
        return Ok(frame_type);
    });
}

#[no_mangle]
#[wasm_error]
pub extern "C" fn render_ui_only() -> Result<()> {
    with_state!(state, {
        state.render_ui_only();
    });
    Ok(())
}

#[no_mangle]
#[wasm_error]
pub extern "C" fn render_blurred_snapshot(blur_radius: f32) -> Result<()> {
    with_state!(state, {
        state.render_blurred_snapshot(blur_radius);
    });
    Ok(())
}

#[no_mangle]
#[wasm_error]
pub extern "C" fn clear_render_include_filter() -> Result<()> {
    with_state!(state, {
        state.clear_include_filter();
    });
    Ok(())
}

#[no_mangle]
#[wasm_error]
pub extern "C" fn set_render_include_filter() -> Result<()> {
    let bytes = mem::bytes();

    let entries: Vec<Uuid> = bytes
        .chunks(size_of::<<Uuid as SerializableResult>::BytesType>())
        .map(|data| Uuid::try_from(data).map_err(|e| Error::RecoverableError(e.to_string())))
        .collect::<Result<Vec<Uuid>>>()?;

    with_state!(state, {
        state.set_include_filter(entries);
    });
    Ok(())
}

#[no_mangle]
#[wasm_error]
pub extern "C" fn render_sync() -> Result<()> {
    with_state!(state, {
        state.rebuild_tiles();
        state
            .render_sync(0)
            .map_err(|_| Error::RecoverableError("Error rendering".to_string()))?;
    });
    Ok(())
}

#[no_mangle]
#[wasm_error]
pub extern "C" fn render_sync_shape(a: u32, b: u32, c: u32, d: u32) -> Result<()> {
    with_state!(state, {
        let id = uuid_from_u32_quartet(a, b, c, d);
        state.use_shape(id);

        // look for an existing root shape, and create it if missing
        let mut was_root_missing = false;
        if !state.shapes.has(&Uuid::nil()) {
            state.shapes.add_shape(Uuid::nil());
            was_root_missing = true;
        }

        if was_root_missing {
            state.set_parent_for_current_shape(Uuid::nil());
        }

        state.rebuild_tiles_from(Some(&id));
        state
            .render_sync_shape(&id, 0)
            .map_err(|e| Error::RecoverableError(e.to_string()))?;
    });
    Ok(())
}

#[no_mangle]
#[wasm_error]
pub extern "C" fn render_from_cache(_: i32) -> Result<()> {
    with_state!(state, {
        // Don't cancel the animation frame — let the async render
        // continue populating the tile HashMap in the background.
        // `continue_render_loop` skips flush_and_submit in fast
        // mode so it won't present stale Target content.  The
        // tile HashMap is position-independent, so tiles rendered
        // for the old viewport can be reused by the next full
        // render at the new viewport position.
        state.render_from_cache();
    });
    Ok(())
}

#[no_mangle]
#[wasm_error]
pub extern "C" fn render_from_backbuffer() -> Result<()> {
    with_state!(state, {
        // Re-present the last fully rendered frame from the Backbuffer with the
        // UI overlay (rulers) redrawn on top. Unlike `render_from_cache`, it does
        // NOT rebuild the Backbuffer from the document tile atlas — that atlas is
        // capped at scale <= 1.0, so on a zoomed-in view its blit is a blurry
        // upscale and swapping it in reads as a flash. Reusing the Backbuffer is
        // pixel-identical at any zoom. Only valid on a stable viewbox (the
        // Backbuffer must still match the current view); pan/zoom keeps using
        // `render_from_cache`.
        state.present_frame();
    });
    Ok(())
}

#[no_mangle]
#[wasm_error]
pub extern "C" fn set_preview_mode(enabled: bool) -> Result<()> {
    get_render_state().set_preview_mode(enabled);
    Ok(())
}

#[no_mangle]
#[wasm_error]
pub extern "C" fn render_preview() -> Result<()> {
    with_state!(state, {
        state.render_preview(performance::get_time());
    });
    Ok(())
}

/// Enter bulk-loading mode. While active, `state.loading` is `true`.
#[no_mangle]
#[wasm_error]
pub extern "C" fn begin_loading() -> Result<()> {
    with_state!(state, {
        state.loading = true;
    });
    Ok(())
}

/// Leave bulk-loading mode. Should be called after the first
/// render so the loading flag is available during that render.
#[no_mangle]
#[wasm_error]
pub extern "C" fn end_loading() -> Result<()> {
    with_state!(state, {
        state.loading = false;
    });
    Ok(())
}

/// Draw a full-screen loading overlay (background + "Loading…" text).
/// Called from CLJS right after begin_loading so the user sees
/// immediate feedback while shapes are being processed.
/// NOTE:
/// This is currently not being used, but it's set there for testing purposes on
/// upcoming tasks
#[no_mangle]
#[wasm_error]
pub extern "C" fn render_loading_overlay() -> Result<()> {
    get_render_state().render_loading_overlay();
    Ok(())
}

#[no_mangle]
#[wasm_error]
pub extern "C" fn reset_canvas() -> Result<()> {
    get_render_state().reset_canvas();
    Ok(())
}

#[no_mangle]
#[wasm_error]
pub extern "C" fn resize_viewbox(width: i32, height: i32) -> Result<()> {
    get_render_state().resize(width, height)?;
    Ok(())
}

#[no_mangle]
#[wasm_error]
pub extern "C" fn set_view(zoom: f32, x: f32, y: f32) -> Result<()> {
    performance::begin_measure!("set_view");
    let render_state = get_render_state();
    render_state.set_view(zoom, x, y);
    performance::end_measure!("set_view");
    Ok(())
}

#[cfg(feature = "profile-macros")]
static mut VIEW_INTERACTION_START: i32 = 0;

#[no_mangle]
#[wasm_error]
pub extern "C" fn set_view_start() -> Result<()> {
    #[cfg(feature = "profile-macros")]
    unsafe {
        VIEW_INTERACTION_START = performance::get_time();
    }
    performance::begin_measure!("set_view_start");
    get_render_state().options.set_fast_mode(true);
    performance::end_measure!("set_view_start");
    Ok(())
}

/// Finishes a view interaction (zoom or pan). Rebuilds the tile index
/// and, for zoom changes, invalidates the tile texture cache so the
/// subsequent render re-draws tiles at full quality.
/// For pure pan (same zoom), cached tiles are preserved so only
/// newly-visible tiles need rendering.
#[no_mangle]
#[wasm_error]
pub extern "C" fn set_view_end() -> Result<()> {
    with_state!(state, {
        performance::begin_measure!("set_view_end");
        let render_state = get_render_state();
        render_state.options.set_fast_mode(false);
        render_state.tile_viewbox.update(&render_state.viewbox);

        if render_state.options.is_profile_rebuild_tiles() {
            state.rebuild_tiles();
        } else if render_state.zoom_changed() {
            // Zoom changed: tile sizes differ so all cached tile
            // textures are invalid (wrong scale).  Rebuild the tile
            // index and clear the tile texture cache, but *preserve*
            // the cache canvas so render_from_cache can show a scaled
            // preview of the old content while new tiles render.
            render_state.rebuild_tile_index(&state.shapes);
            render_state.surfaces.invalidate_tile_cache();
        } else {
            // Pure pan at the same zoom level: tile contents have not
            // changed — only the viewport position moved. Update the
            // tile index (which tiles are in the interest area) but
            // keep cached tile textures so the render can blit them
            // instead of re-drawing every visible tile from scratch.
            render_state.rebuild_tile_index(&state.shapes);
        }
        // Avoid `reset_canvas` on the post-gesture render (pan at stable zoom).
        if !render_state.options.is_profile_rebuild_tiles() {
            render_state.preserve_target_during_render = true;
        }
        wasm::text::layout_texts_in_view(state);
        performance::end_measure!("set_view_end");
    });
    Ok(())
}

/// Enter interactive transform mode (drag / resize / rotate of a
/// shape). Activates the same expensive-effect skipping as pan/zoom
/// (`fast_mode`) but keeps per-frame flushing enabled so the Target is
/// presented every rAF, and triggers atlas-backed backdrops so
/// invalidated tiles do not appear sequentially or flicker.
#[no_mangle]
#[wasm_error]
pub extern "C" fn set_modifiers_start() -> Result<()> {
    performance::begin_measure!("set_modifiers_start");
    let render_state = get_render_state();
    render_state.moving_extrects.clear();
    render_state.options.set_fast_mode(true);
    render_state.options.set_interactive_transform(true);
    performance::end_measure!("set_modifiers_start");
    Ok(())
}

/// Leave interactive transform mode and cancel any pending async
/// render scheduled under it. The caller is responsible for triggering
/// a final full-quality render (typically via `_render`) once the
/// modifiers have been committed.
#[no_mangle]
#[wasm_error]
pub extern "C" fn set_modifiers_end() -> Result<()> {
    performance::begin_measure!("set_modifiers_end");
    let render_state = get_render_state();
    render_state.moving_extrects.clear();
    render_state.options.set_fast_mode(false);
    render_state.options.set_interactive_transform(false);
    performance::end_measure!("set_modifiers_end");
    Ok(())
}

#[no_mangle]
#[wasm_error]
pub extern "C" fn clear_focus_mode() -> Result<()> {
    with_state!(state, {
        state.clear_focus_mode();
    });
    Ok(())
}

#[no_mangle]
#[wasm_error]
pub extern "C" fn set_focus_mode() -> Result<()> {
    let bytes = mem::bytes();

    let entries: Vec<Uuid> = bytes
        .chunks(size_of::<<Uuid as SerializableResult>::BytesType>())
        .map(|data| Uuid::try_from(data).map_err(|e| Error::RecoverableError(e.to_string())))
        .collect::<Result<Vec<Uuid>>>()?;

    with_state!(state, {
        state.set_focus_mode(entries);
    });
    Ok(())
}

#[no_mangle]
#[wasm_error]
pub extern "C" fn init_shapes_pool(capacity: usize) -> Result<()> {
    with_state!(state, {
        state.init_shapes_pool(capacity);
    });
    Ok(())
}

#[no_mangle]
#[wasm_error]
pub extern "C" fn set_active_page(a: u32, b: u32, c: u32, d: u32, for_display: u8) -> Result<()> {
    with_state!(state, {
        let page_id = uuid_from_u32_quartet(a, b, c, d);
        state.set_active_page(page_id, for_display != 0);
    });
    Ok(())
}

#[no_mangle]
#[wasm_error]
pub extern "C" fn clear_page_pools() -> Result<()> {
    with_state!(state, {
        state.clear_page_pools();
    });
    Ok(())
}

#[no_mangle]
#[wasm_error]
pub extern "C" fn ensure_page_pool(a: u32, b: u32, c: u32, d: u32, capacity: usize) -> Result<()> {
    with_state!(state, {
        let page_id = uuid_from_u32_quartet(a, b, c, d);
        state.ensure_page_pool(page_id, capacity);
    });
    Ok(())
}

#[no_mangle]
#[wasm_error]
pub extern "C" fn has_page_pool(a: u32, b: u32, c: u32, d: u32) -> Result<bool> {
    with_state!(state, {
        let page_id = uuid_from_u32_quartet(a, b, c, d);
        return Ok(state.has_page_pool(&page_id));
    });
}

#[no_mangle]
#[wasm_error]
pub extern "C" fn drop_page_pool(a: u32, b: u32, c: u32, d: u32) -> Result<bool> {
    with_state!(state, {
        let page_id = uuid_from_u32_quartet(a, b, c, d);
        return Ok(state.drop_page_pool(page_id));
    });
}

#[no_mangle]
#[wasm_error]
pub extern "C" fn get_retained_page_pool_count() -> Result<u32> {
    with_state!(state, {
        return Ok(state.retained_page_pool_count() as u32);
    });
}

#[no_mangle]
#[wasm_error]
pub extern "C" fn get_retained_shape_count() -> Result<u32> {
    with_state!(state, {
        return Ok(state.retained_shape_count() as u32);
    });
}

#[no_mangle]
#[wasm_error]
pub extern "C" fn get_retained_pools_approx_heap_bytes() -> Result<f64> {
    with_state!(state, {
        return Ok(state.retained_pools_approx_heap_bytes() as f64);
    });
}

#[no_mangle]
#[wasm_error]
pub extern "C" fn get_doc_atlas_approx_bytes() -> Result<f64> {
    if !has_render_state() {
        return Ok(0.0);
    }
    Ok(get_render_state().surfaces.doc_atlas_approx_bytes() as f64)
}

#[no_mangle]
#[wasm_error]
pub extern "C" fn get_tile_atlas_approx_bytes() -> Result<f64> {
    if !has_render_state() {
        return Ok(0.0);
    }
    Ok(get_render_state().surfaces.tile_atlas_approx_bytes() as f64)
}

#[no_mangle]
#[wasm_error]
pub extern "C" fn get_scratch_surfaces_approx_bytes() -> Result<f64> {
    if !has_render_state() {
        return Ok(0.0);
    }
    Ok(get_render_state()
        .surfaces
        .scratch_surfaces_approx_bytes() as f64)
}

#[no_mangle]
#[wasm_error]
pub extern "C" fn get_image_store_approx_bytes() -> Result<f64> {
    if !has_render_resources() {
        return Ok(0.0);
    }
    Ok(get_resources().images.total_bytes() as f64)
}

#[no_mangle]
#[wasm_error]
pub extern "C" fn get_image_store_count() -> Result<u32> {
    if !has_render_resources() {
        return Ok(0);
    }
    Ok(get_resources().images.len() as u32)
}

#[no_mangle]
#[wasm_error]
pub extern "C" fn use_shape(a: u32, b: u32, c: u32, d: u32) -> Result<()> {
    with_state!(state, {
        let id = uuid_from_u32_quartet(a, b, c, d);
        state.use_shape(id);
    });
    Ok(())
}

#[no_mangle]
#[wasm_error]
pub extern "C" fn has_shape(a: u32, b: u32, c: u32, d: u32) -> Result<bool> {
    with_state!(state, {
        let id = uuid_from_u32_quartet(a, b, c, d);
        return Ok(state.has_shape(id));
    });
}

#[no_mangle]
#[wasm_error]
pub extern "C" fn set_parent(a: u32, b: u32, c: u32, d: u32) -> Result<()> {
    with_state!(state, {
        let id = uuid_from_u32_quartet(a, b, c, d);
        state.set_parent_for_current_shape(id);
    });
    Ok(())
}

#[no_mangle]
#[wasm_error]
pub extern "C" fn set_shape_masked_group(masked: bool) -> Result<()> {
    with_current_shape_mut!(state, |shape: &mut Shape| {
        shape.set_masked(masked);
    });
    Ok(())
}

#[no_mangle]
#[wasm_error]
pub extern "C" fn set_shape_selrect(left: f32, top: f32, right: f32, bottom: f32) -> Result<()> {
    with_current_shape_mut!(state, |shape: &mut Shape| {
        shape.set_selrect(left, top, right, bottom);
    });
    Ok(())
}

#[no_mangle]
#[wasm_error]
pub extern "C" fn set_shape_clip_content(clip_content: bool) -> Result<()> {
    with_current_shape_mut!(state, |shape: &mut Shape| {
        shape.set_clip(clip_content);
    });
    Ok(())
}

#[no_mangle]
#[wasm_error]
pub extern "C" fn set_shape_rotation(rotation: f32) -> Result<()> {
    with_current_shape_mut!(state, |shape: &mut Shape| {
        shape.set_rotation(rotation);
    });
    Ok(())
}

#[no_mangle]
#[wasm_error]
pub extern "C" fn set_shape_transform(
    a: f32,
    b: f32,
    c: f32,
    d: f32,
    e: f32,
    f: f32,
) -> Result<()> {
    with_current_shape_mut!(state, |shape: &mut Shape| {
        shape.set_transform(a, b, c, d, e, f);
    });
    Ok(())
}

fn set_children_set(entries: Vec<Uuid>) -> Result<()> {
    with_state!(state, {
        state.set_current_shape_children(entries)?;
    });
    Ok(())
}

#[no_mangle]
#[wasm_error]
pub extern "C" fn set_children_0() -> Result<()> {
    let entries = vec![];
    set_children_set(entries)?;
    Ok(())
}

#[no_mangle]
#[wasm_error]
pub extern "C" fn set_children() -> Result<()> {
    let bytes = mem::bytes_or_empty();

    let entries: Vec<Uuid> = bytes
        .chunks(size_of::<<Uuid as SerializableResult>::BytesType>())
        .map(|data| Uuid::try_from(data).map_err(|e| Error::CriticalError(e.to_string())))
        .collect::<Result<Vec<Uuid>>>()?;

    set_children_set(entries)?;

    if !bytes.is_empty() {
        mem::free_bytes()?;
    }

    Ok(())
}

#[no_mangle]
#[wasm_error]
pub extern "C" fn is_image_cached(
    a: u32,
    b: u32,
    c: u32,
    d: u32,
    is_thumbnail: bool,
) -> Result<bool> {
    let id = uuid_from_u32_quartet(a, b, c, d);
    let result = get_resources().images.contains(&id, is_thumbnail);
    Ok(result)
}

/// Evicts least-recently-used images until the store retains at most
/// `max_bytes` bytes of image data. Called by the headless exporter between
/// requests — never mid-render, so an image can't disappear under a running
/// export; evicted images are re-provisioned by later requests that need
/// them. Returns the number of evicted images.
#[no_mangle]
#[wasm_error]
pub extern "C" fn evict_images_to_budget(max_bytes: u32) -> Result<u32> {
    let evicted = get_resources().images.evict_to_budget(max_bytes as usize);
    Ok(evicted as u32)
}

#[no_mangle]
#[wasm_error]
pub extern "C" fn set_shape_svg_raw_content() -> Result<()> {
    with_current_shape_mut!(state, |shape: &mut Shape| {
        let bytes = mem::bytes();
        let svg_raw_content = String::from_utf8(bytes)
            .map_err(|e| Error::RecoverableError(e.to_string()))?
            .trim_end_matches('\0')
            .to_string();

        let font_manager = skia::FontMgr::from(get_resources().fonts.font_provider().clone());
        shape.set_svg_raw_content(svg_raw_content);
        shape.update_svg_raw_content(font_manager);
    });

    Ok(())
}

#[no_mangle]
#[wasm_error]
pub extern "C" fn set_shape_opacity(opacity: f32) -> Result<()> {
    with_current_shape_mut!(state, |shape: &mut Shape| {
        shape.set_opacity(opacity);
    });
    Ok(())
}

#[no_mangle]
#[wasm_error]
pub extern "C" fn set_shape_hidden(hidden: bool) -> Result<()> {
    with_current_shape_mut!(state, |shape: &mut Shape| {
        shape.set_hidden(hidden);
    });
    Ok(())
}

#[no_mangle]
#[wasm_error]
pub extern "C" fn set_shape_hide_fill_on_export(hide: bool) -> Result<()> {
    with_current_shape_mut!(state, |shape: &mut Shape| {
        shape.set_hide_fill_on_export(hide);
    });
    Ok(())
}

#[no_mangle]
#[wasm_error]
pub extern "C" fn set_shape_corners(r1: f32, r2: f32, r3: f32, r4: f32) -> Result<()> {
    with_current_shape_mut!(state, |shape: &mut Shape| {
        shape.set_corners((r1, r2, r3, r4));
    });
    Ok(())
}

#[no_mangle]
#[wasm_error]
pub extern "C" fn get_selection_rect() -> Result<*mut u8> {
    let bytes = mem::bytes();

    let entries: Vec<Uuid> = bytes
        .chunks(16)
        .map(|bytes| {
            uuid_from_u32_quartet(
                u32::from_le_bytes([bytes[0], bytes[1], bytes[2], bytes[3]]),
                u32::from_le_bytes([bytes[4], bytes[5], bytes[6], bytes[7]]),
                u32::from_le_bytes([bytes[8], bytes[9], bytes[10], bytes[11]]),
                u32::from_le_bytes([bytes[12], bytes[13], bytes[14], bytes[15]]),
            )
        })
        .collect();

    let result_bound = with_state!(state, {
        let bbs: Vec<_> = entries
            .iter()
            .flat_map(|id| state.shapes.get(id).map(|b| b.bounds()))
            .collect();

        if bbs.len() == 1 {
            bbs[0]
        } else {
            Bounds::join_bounds(&bbs)
        }
    });

    let width = result_bound.width();
    let height = result_bound.height();
    let center = result_bound.center();
    let transform = result_bound.transform_matrix().unwrap_or(Matrix::default());

    let mut bytes = vec![0; 40];
    bytes[0..4].clone_from_slice(&width.to_le_bytes());
    bytes[4..8].clone_from_slice(&height.to_le_bytes());
    bytes[8..12].clone_from_slice(&center.x.to_le_bytes());
    bytes[12..16].clone_from_slice(&center.y.to_le_bytes());
    bytes[16..20].clone_from_slice(&transform[0].to_le_bytes());
    bytes[20..24].clone_from_slice(&transform[3].to_le_bytes());
    bytes[24..28].clone_from_slice(&transform[1].to_le_bytes());
    bytes[28..32].clone_from_slice(&transform[4].to_le_bytes());
    bytes[32..36].clone_from_slice(&transform[2].to_le_bytes());
    bytes[36..40].clone_from_slice(&transform[5].to_le_bytes());
    Ok(mem::write_bytes(bytes))
}

#[no_mangle]
#[wasm_error]
pub extern "C" fn set_structure_modifiers() -> Result<()> {
    let bytes = mem::bytes();

    let entries: Vec<StructureEntry> = bytes
        .chunks(44)
        .map(|chunk| {
            let data = chunk
                .try_into()
                .map_err(|_| Error::CriticalError("Invalid StructureEntry bytes".to_string()))?;
            Ok(StructureEntry::from_bytes(data))
        })
        .collect::<Result<Vec<_>>>()?;

    with_state!(state, {
        let mut structure = HashMap::new();
        let mut scale_content = HashMap::new();
        for entry in entries {
            match entry.entry_type {
                StructureEntryType::ScaleContent => {
                    let Some(shape) = state.shapes.get(&entry.id) else {
                        continue;
                    };
                    for id in shape.all_children(&state.shapes, true, true) {
                        scale_content.insert(id, entry.value);
                    }
                }
                _ => {
                    structure.entry(entry.parent).or_insert_with(Vec::new);
                    structure
                        .get_mut(&entry.parent)
                        .ok_or(Error::CriticalError(
                            "Parent not found for entry".to_string(),
                        ))?
                        .push(entry);
                }
            }
        }
        if !scale_content.is_empty() {
            state.shapes.set_scale_content(scale_content);
        }
        if !structure.is_empty() {
            state.shapes.set_structure(structure);
        }
    });

    mem::free_bytes()?;
    Ok(())
}

#[no_mangle]
#[wasm_error]
pub extern "C" fn clean_modifiers() -> Result<()> {
    with_state!(state, {
        let render_state = get_render_state();
        let prev_modifier_ids = state.shapes.clean_all();
        // Skip the tile-cache cleanup during interactive transform: the
        // per-rAF `rebuild_modifier_tiles` in `render()` already evicts
        // the same tiles for the active modifier set, so the eviction
        // here is redundant and doubles the per-emission cost.
        if !prev_modifier_ids.is_empty() && !render_state.options.is_interactive_transform() {
            render_state.update_tiles_shapes(&prev_modifier_ids, &state.shapes)?;
        }
    });
    Ok(())
}

#[no_mangle]
#[wasm_error]
pub extern "C" fn set_modifiers() -> Result<()> {
    let bytes = mem::bytes();

    let entries: Vec<TransformEntry> = bytes
        .chunks(size_of::<<TransformEntry as SerializableResult>::BytesType>())
        .map(|data| TransformEntry::try_from(data).map_err(|e| Error::CriticalError(e.to_string())))
        .collect::<Result<Vec<_>>>()?;

    let mut modifiers = HashMap::new();
    let mut ids = Vec::<Uuid>::new();
    for entry in entries {
        modifiers.insert(entry.id, entry.transform);
        ids.push(entry.id);
    }

    with_state!(state, {
        state.set_modifiers(modifiers);
        if !get_render_state().options.is_interactive_transform() {
            state.rebuild_modifier_tiles(&ids)?;
        }
    });
    Ok(())
}

#[no_mangle]
#[wasm_error]
pub extern "C" fn start_temp_objects() -> Result<()> {
    get_design_state().start_temp_objects()?;
    Ok(())
}

#[no_mangle]
#[wasm_error]
pub extern "C" fn end_temp_objects() -> Result<()> {
    get_design_state().end_temp_objects()?;
    Ok(())
}

#[no_mangle]
#[wasm_error]
pub extern "C" fn get_shape_extrect(a: u32, b: u32, c: u32, d: u32) -> Result<*mut u8> {
    let id = uuid_from_u32_quartet(a, b, c, d);

    with_state!(state, {
        let Some(shape) = state.shapes.get(&id) else {
            return Err(Error::CriticalError("Shape not found".to_string()));
        };
        let extrect = get_render_state().get_cached_extrect(shape, &state.shapes, 1.0);
        let mut buf = Vec::with_capacity(16);
        buf.extend_from_slice(&extrect.x().to_le_bytes());
        buf.extend_from_slice(&extrect.y().to_le_bytes());
        buf.extend_from_slice(&extrect.width().to_le_bytes());
        buf.extend_from_slice(&extrect.height().to_le_bytes());
        Ok(mem::write_bytes(buf))
    })
}

/// Raster image via the GPU surface. Returns `[len][width][height][bytes]`
/// (LE). `format` selects the encoder: 0 = PNG, 1 = JPEG, 2 = WEBP (see
/// `RasterFormat`). `export` drops the root's fills when it hides them on
/// export; thumbnails keep them.
#[no_mangle]
#[wasm_error]
pub extern "C" fn render_shape_pixels(
    a: u32,
    b: u32,
    c: u32,
    d: u32,
    scale: f32,
    format: u32,
    export: bool,
) -> Result<*mut u8> {
    let id = uuid_from_u32_quartet(a, b, c, d);

    if !scale.is_finite() {
        return Err(Error::CriticalError("Scale is not finite".to_string()));
    }

    let format = RasterFormat::from_u32(format)?;

    with_state!(state, {
        let (data, width, height) =
            state.render_shape_pixels(&id, scale, performance::get_time(), format, export)?;

        let len = data.len() as u32;
        let mut buf = Vec::with_capacity(4 + data.len());
        buf.extend_from_slice(&len.to_le_bytes());
        buf.extend_from_slice(&width.to_le_bytes());
        buf.extend_from_slice(&height.to_le_bytes());
        buf.extend_from_slice(&data);
        Ok(mem::write_bytes(buf))
    })
}

#[no_mangle]
pub extern "C" fn export_target(a: u32, b: u32, c: u32, d: u32, scale: f32, format: u32) -> u32 {
    let id = uuid_from_u32_quartet(a, b, c, d);
    let Ok(format) = RasterFormat::from_u32(format) else {
        return 1;
    };

    with_state!(state, {
        let Some(shape) = state.shapes.get(&id) else {
            return 1;
        };
        let extrect = get_render_state().get_cached_extrect(shape, &state.shapes, scale);
        let width = (scale * extrect.width()).ceil() as i32;
        let height = (scale * extrect.height()).ceil() as i32;
        let max_size = get_gpu_state().max_surface_size();
        if width <= max_size && height <= max_size {
            0
        } else if format.fits_raster(width, height) {
            1
        } else {
            2
        }
    })
}

#[no_mangle]
pub extern "C" fn render_stats() {
    get_render_state().print_stats();
}

#[no_mangle]
pub fn free_gpu_resources() {
    get_render_state().free_gpu_resources();
}

#[no_mangle]
#[wasm_error]
pub extern "C" fn render_shape_pdf(a: u32, b: u32, c: u32, d: u32) -> Result<*mut u8> {
    let id = uuid_from_u32_quartet(a, b, c, d);

    with_state!(state, {
        let data = state.render_shape_pdf(&id)?;

        let len = data.len() as u32;
        let mut buf = Vec::with_capacity(4 + data.len());
        buf.extend_from_slice(&len.to_le_bytes());
        buf.extend_from_slice(&data);
        Ok(mem::write_bytes(buf))
    })
}

/// Multi-page PDF: shape UUIDs are read from the transfer buffer (16 bytes
/// each, same layout as `set_focus_mode`). Returns `[len u32 LE][pdf bytes]`.
#[no_mangle]
#[wasm_error]
pub extern "C" fn render_shapes_pdf() -> Result<*mut u8> {
    let bytes = mem::bytes();
    let ids: Vec<Uuid> = bytes
        .chunks(size_of::<<Uuid as SerializableResult>::BytesType>())
        .map(|data| Uuid::try_from(data).map_err(|e| Error::RecoverableError(e.to_string())))
        .collect::<Result<Vec<Uuid>>>()?;

    with_state!(state, {
        let data = state.render_shapes_pdf(&ids)?;

        let len = data.len() as u32;
        let mut buf = Vec::with_capacity(4 + data.len());
        buf.extend_from_slice(&len.to_le_bytes());
        buf.extend_from_slice(&data);
        Ok(mem::write_bytes(buf))
    })
}

/// Starts a progressive multi-page PDF session (see `pdf_export_add_page` /
/// `pdf_export_finish`). Replaces any previous session.
#[no_mangle]
#[wasm_error]
pub extern "C" fn pdf_export_begin() -> Result<()> {
    with_state!(state, { state.pdf_export_begin() })
}

/// Appends one shape as a page of the current PDF export session.
#[no_mangle]
#[wasm_error]
pub extern "C" fn pdf_export_add_page(a: u32, b: u32, c: u32, d: u32) -> Result<()> {
    let id = uuid_from_u32_quartet(a, b, c, d);
    with_state!(state, { state.pdf_export_add_page(&id) })
}

/// Finishes the PDF export session and returns `[len u32 LE][pdf bytes]`.
#[no_mangle]
#[wasm_error]
pub extern "C" fn pdf_export_finish() -> Result<*mut u8> {
    with_state!(state, {
        let data = state.pdf_export_finish()?;

        let len = data.len() as u32;
        let mut buf = Vec::with_capacity(4 + data.len());
        buf.extend_from_slice(&len.to_le_bytes());
        buf.extend_from_slice(&data);
        Ok(mem::write_bytes(buf))
    })
}

/// Aborts the current PDF export session, if any.
#[no_mangle]
#[wasm_error]
pub extern "C" fn pdf_export_abort() -> Result<()> {
    with_state!(state, {
        state.pdf_export_abort();
    });
    Ok(())
}

#[no_mangle]
#[wasm_error]
pub extern "C" fn render_shape_svg(a: u32, b: u32, c: u32, d: u32, scale: f32) -> Result<*mut u8> {
    let id = uuid_from_u32_quartet(a, b, c, d);

    with_state!(state, {
        let data = state.render_shape_svg(&id, scale)?;

        let len = data.len() as u32;
        let mut buf = Vec::with_capacity(4 + data.len());
        buf.extend_from_slice(&len.to_le_bytes());
        buf.extend_from_slice(&data);
        Ok(mem::write_bytes(buf))
    })
}

/// Multi-root SVG: shape UUIDs are read from the transfer buffer (16 bytes
/// each, same layout as `render_shapes_pdf`). Returns `[len u32 LE][svg bytes]`.
#[no_mangle]
#[wasm_error]
pub extern "C" fn render_shapes_svg(scale: f32) -> Result<*mut u8> {
    let bytes = mem::bytes();
    let ids: Vec<Uuid> = bytes
        .chunks(size_of::<<Uuid as SerializableResult>::BytesType>())
        .map(|data| Uuid::try_from(data).map_err(|e| Error::RecoverableError(e.to_string())))
        .collect::<Result<Vec<Uuid>>>()?;

    with_state!(state, {
        let data = state.render_shapes_svg(&ids, scale)?;

        let len = data.len() as u32;
        let mut buf = Vec::with_capacity(4 + data.len());
        buf.extend_from_slice(&len.to_le_bytes());
        buf.extend_from_slice(&data);
        Ok(mem::write_bytes(buf))
    })
}

/// Raster image via CPU (no GPU/WebGL). Returns `[len][width][height][bytes]`
/// (LE), same layout as `render_shape_pixels`. `format` selects the encoder:
/// 0 = PNG, 1 = JPEG, 2 = WEBP (see `RasterFormat`).
#[no_mangle]
#[wasm_error]
pub extern "C" fn render_shape_raster(
    a: u32,
    b: u32,
    c: u32,
    d: u32,
    scale: f32,
    format: u32,
) -> Result<*mut u8> {
    let id = uuid_from_u32_quartet(a, b, c, d);

    if !scale.is_finite() {
        return Err(Error::CriticalError("Scale is not finite".to_string()));
    }

    let format = RasterFormat::from_u32(format)?;

    with_state!(state, {
        let (data, width, height) = state.render_shape_raster(&id, scale, format)?;

        let len = data.len() as u32;
        let mut buf = Vec::with_capacity(12 + data.len());
        buf.extend_from_slice(&len.to_le_bytes());
        buf.extend_from_slice(&width.to_le_bytes());
        buf.extend_from_slice(&height.to_le_bytes());
        buf.extend_from_slice(&data);
        Ok(mem::write_bytes(buf))
    })
}

pub fn main() {
    // Why an empty main?
    // Right now with the target `wasm32-unknown-emscripten` it is not possible
    // to compile a rust project without a main and generate the necessary glue
    // code. So the only option is to compile it with an empty main.
}
