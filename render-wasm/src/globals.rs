use macros::wasm_error;

#[cfg(target_arch = "wasm32")]
use crate::emscripten::init_gl;

use crate::mem;
use crate::render::{gpu_state::GpuState, release_font_caches, RenderResources, RenderState};
use crate::state::{State, TextEditorState, UIState};

static mut DESIGN_STATE: *mut State = std::ptr::null_mut();
static mut GPU_STATE: *mut GpuState = std::ptr::null_mut();
static mut RENDER_STATE: *mut RenderState = std::ptr::null_mut();
static mut UI_STATE: *mut UIState = std::ptr::null_mut();
static mut TEXT_EDITOR_STATE: *mut TextEditorState = std::ptr::null_mut();
static mut RENDER_RESOURCES: *mut RenderResources = std::ptr::null_mut();

pub(crate) fn get_design_state() -> &'static mut State {
    unsafe {
        assert!(!DESIGN_STATE.is_null(), "Design State is null");
        &mut *DESIGN_STATE
    }
}

#[inline(always)]
pub(crate) fn get_gpu_state() -> &'static mut GpuState {
    unsafe {
        assert!(
            !GPU_STATE.is_null(),
            "GPU State is null (headless instance?)"
        );
        &mut *GPU_STATE
    }
}

#[inline(always)]
pub(crate) fn get_render_state() -> &'static mut RenderState {
    unsafe {
        assert!(!RENDER_STATE.is_null(), "Render State is null");
        &mut *RENDER_STATE
    }
}

#[inline(always)]
pub(crate) fn current_browser() -> u8 {
    unsafe {
        if DESIGN_STATE.is_null() {
            0
        } else {
            (*DESIGN_STATE).current_browser
        }
    }
}

#[inline(always)]
pub(crate) fn has_render_state() -> bool {
    unsafe { !RENDER_STATE.is_null() }
}

#[inline(always)]
pub(crate) fn has_render_resources() -> bool {
    unsafe { !RENDER_RESOURCES.is_null() }
}

#[inline(always)]
pub(crate) fn get_resources() -> &'static mut RenderResources {
    unsafe {
        assert!(!RENDER_RESOURCES.is_null(), "Render Resources is null");
        &mut *RENDER_RESOURCES
    }
}

#[inline(always)]
pub(crate) fn get_text_editor_state() -> &'static mut TextEditorState {
    unsafe {
        assert!(!TEXT_EDITOR_STATE.is_null(), "Text Editor state is null");
        &mut *TEXT_EDITOR_STATE
    }
}

#[inline(always)]
pub(crate) fn get_ui_state() -> &'static mut UIState {
    unsafe {
        assert!(!UI_STATE.is_null(), "UI State is null");
        &mut *UI_STATE
    }
}

// FIXME: These with_state* macros should be using our CriticalError instead of expect.
// But to do that, we need to not use them at domain-level (i.e. in business logic), just
// in the context of the wasm call.
#[macro_export]
macro_rules! with_state {
    ($state:ident, $block:block) => {{
        use $crate::globals::get_design_state;
        let $state = get_design_state();
        $block
    }};
}

#[macro_export]
macro_rules! with_current_shape_mut {
    ($state:ident, |$shape:ident: &mut Shape| $block:block) => {
        use $crate::globals::get_design_state;
        let $state = get_design_state();
        $state.touch_current();
        if let Some($shape) = $state.current_shape_mut() {
            $block
        }
    };
}

#[macro_export]
macro_rules! with_current_shape {
    ($state:ident, |$shape:ident: &Shape| $block:block) => {
        use $crate::globals::get_design_state;
        let $state = get_design_state();
        if let Some($shape) = $state.current_shape() {
            $block
        }
    };
}

/// Scoped override of the global render resources pointer for unit tests.
#[cfg(test)]
pub(crate) struct TestRenderResourcesGuard {
    prev: *mut RenderResources,
    _lock: std::sync::MutexGuard<'static, ()>,
}

#[cfg(test)]
static TEST_RENDER_RESOURCES_LOCK: std::sync::Mutex<()> = std::sync::Mutex::new(());

#[cfg(test)]
impl TestRenderResourcesGuard {
    pub(crate) fn install(resources: &mut RenderResources) -> Self {
        let lock = TEST_RENDER_RESOURCES_LOCK
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        let prev = unsafe { RENDER_RESOURCES };
        unsafe { RENDER_RESOURCES = resources as *mut _ };
        Self { prev, _lock: lock }
    }
}

#[cfg(test)]
impl Drop for TestRenderResourcesGuard {
    fn drop(&mut self) {
        unsafe { RENDER_RESOURCES = self.prev };
    }
}

/// Initializes GPUState.
fn gpu_init() {
    unsafe {
        let gpu_state = GpuState::try_new().expect("Cannot initialize GPU State");
        GPU_STATE = Box::into_raw(Box::new(gpu_state));
    }
}

/// Initializes RenderState.
fn render_init(width: i32, height: i32) {
    unsafe {
        let render_state =
            RenderState::try_new(width, height).expect("Cannot initialize RenderState");
        RENDER_STATE = Box::into_raw(Box::new(render_state));
    }
}

/// Initializes the interactive RenderResources (GPU image store).
fn resources_init() {
    unsafe {
        let resources = RenderResources::try_new().expect("Cannot initialize RenderResources");
        RENDER_RESOURCES = Box::into_raw(Box::new(resources));
    }
}

/// Initializes GPU-free RenderResources for the headless export path.
fn resources_init_headless() {
    unsafe {
        let resources = RenderResources::try_new_headless()
            .expect("Cannot initialize headless RenderResources");
        RENDER_RESOURCES = Box::into_raw(Box::new(resources));
    }
}

/// Initializes DesignState.
fn design_init() {
    unsafe {
        let design_state = State::new();
        DESIGN_STATE = Box::into_raw(Box::new(design_state));
    }
}

/// Initializes TextEditorState.
fn text_editor_init() {
    unsafe {
        let text_editor_state = TextEditorState::new();
        TEXT_EDITOR_STATE = Box::into_raw(Box::new(text_editor_state));
    }
}

/// Initializes UIState.
fn ui_init() {
    unsafe {
        let ui_state = UIState::new();
        UI_STATE = Box::into_raw(Box::new(ui_state));
    }
}

#[no_mangle]
pub extern "C" fn has_renderer_state() -> bool {
    unsafe {
        !DESIGN_STATE.is_null()
            || !GPU_STATE.is_null()
            || !RENDER_STATE.is_null()
            || !UI_STATE.is_null()
            || !TEXT_EDITOR_STATE.is_null()
            || !RENDER_RESOURCES.is_null()
    }
}

#[no_mangle]
#[wasm_error]
pub extern "C" fn init(width: i32, height: i32) -> Result<bool> {
    if has_renderer_state() {
        return Ok(false);
    }
    #[cfg(target_arch = "wasm32")]
    init_gl!();
    gpu_init();
    resources_init();
    render_init(width, height);
    text_editor_init();
    design_init();
    ui_init();
    Ok(true)
}

/// Boots the engine for headless export with no GPU/WebGL context: only
/// `RenderResources` (GPU-free) + the design state. The export (raster/PDF)
/// paths render onto their own surface; the interactive render loop is not
/// available on an instance initialized this way. `width`/`height` are kept for
/// API symmetry with `init` but unused — the export sizes from shape bounds.
#[no_mangle]
#[wasm_error]
pub extern "C" fn init_headless(_width: i32, _height: i32) -> Result<bool> {
    if has_renderer_state() {
        return Ok(false);
    }
    resources_init_headless();
    design_init();
    Ok(true)
}

unsafe fn drop_global<T>(slot: *mut *mut T) {
    let ptr = std::ptr::replace(slot, std::ptr::null_mut());
    if !ptr.is_null() {
        drop(Box::from_raw(ptr));
    }
}

#[no_mangle]
#[wasm_error]
pub extern "C" fn clean_up() -> Result<()> {
    if has_render_state() {
        // Abandons the GL context, so the drops below issue no GL calls.
        get_render_state().prepare_context_loss_cleanup();
    }
    unsafe {
        drop_global(std::ptr::addr_of_mut!(DESIGN_STATE));
        drop_global(std::ptr::addr_of_mut!(TEXT_EDITOR_STATE));
        drop_global(std::ptr::addr_of_mut!(UI_STATE));
        drop_global(std::ptr::addr_of_mut!(RENDER_STATE));
        drop_global(std::ptr::addr_of_mut!(RENDER_RESOURCES));
        drop_global(std::ptr::addr_of_mut!(GPU_STATE));
    }
    release_font_caches();
    mem::free_bytes()?;
    Ok(())
}

#[cfg(all(test, not(target_arch = "wasm32")))]
mod tests {
    use super::*;

    #[test]
    fn headless_init_preserves_the_active_scene_until_cleanup() {
        const CHILD: &str = "PENPOT_TEST_RENDERER_INIT_CHILD";
        if std::env::var_os(CHILD).is_none() {
            let output = std::process::Command::new(std::env::current_exe().unwrap())
                .args([
                    "--exact",
                    "globals::tests::headless_init_preserves_the_active_scene_until_cleanup",
                ])
                .env(CHILD, "1")
                .output()
                .unwrap();
            let stdout = String::from_utf8_lossy(&output.stdout);
            assert!(
                output.status.success() && stdout.contains("1 passed"),
                "{stdout}{}",
                String::from_utf8_lossy(&output.stderr)
            );
            return;
        }

        assert!(init_headless(1, 1));
        crate::use_shape(0, 0, 0, 1);

        let replaced = init_headless(1, 1);
        let preserved = crate::has_shape(0, 0, 0, 1);
        clean_up();

        assert!(init_headless(1, 1));
        let fresh = !crate::has_shape(0, 0, 0, 1);
        let frame = crate::render(0, 0);
        clean_up();

        assert!(!replaced);
        assert!(preserved, "a second init must preserve the active scene");
        assert!(fresh, "init after cleanup must start an empty scene");
        assert!(
            matches!(frame, crate::render::FrameType::None),
            "rendering before the page root is installed returns no frame"
        );
    }
}
