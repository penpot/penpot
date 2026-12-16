//! Kitchen's runtime in the renderer: which experiments are active, and
//! the data they keep on shapes and texts.
//!
//! Core never calls it. In the tree the Kitchen weaver builds, the
//! dispatchers of `#[macros::overridable]` read the active set here, and
//! `Shape`, `TextContent` and the structs experiments name in
//! `wasm.extends` get a `kitchen` field of type `Extension`. A struct that
//! derives `Copy` can't hold one.
//! An experiment is known by its index in the registry, at most 64.
#![allow(dead_code)]

use std::any::Any;
use std::fmt::Debug;
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicU8, Ordering};

use macros::wasm_error;

pub mod installed;

pub const MAX_EXPERIMENTS: u32 = 64;

static ACTIVE: AtomicU64 = AtomicU64::new(0);
static VARIANTS: [AtomicU8; MAX_EXPERIMENTS as usize] =
    [const { AtomicU8::new(0) }; MAX_EXPERIMENTS as usize];
/// Whether a variant changed since the active set was last sent.
static VARIANT_CHANGED: AtomicBool = AtomicBool::new(false);

/// Whether any experiment in `mask`, a bit per registry index, is active.
#[inline]
pub fn is_any_active(mask: u64) -> bool {
    ACTIVE.load(Ordering::Relaxed) & mask != 0
}

#[inline]
pub fn is_active(index: u32) -> bool {
    is_any_active(1 << index)
}

/// The variant of the experiment at `index`: its position in the
/// manifest's variants, 0 for the default.
#[inline]
pub fn get_variant(index: u32) -> u8 {
    VARIANTS[index as usize].load(Ordering::Relaxed)
}

pub fn set_active(active: u64) {
    ACTIVE.store(active, Ordering::Relaxed);
}

pub fn set_variant(index: u32, variant: u8) {
    VARIANTS[index as usize].store(variant, Ordering::Relaxed);
}

/// Drops what the renderer worked out under the previous active set:
/// the bounds of every shape, and every tile.
fn forget_rendered() {
    if !crate::globals::has_render_state() {
        return;
    }
    let state = crate::globals::get_design_state();
    for shape in state.shapes.iter_mut() {
        shape.invalidate_bounds();
        shape.invalidate_extrect();
    }
    state.rebuild_tiles();
}

/// Sets the active experiments, a bit per registry index split in two
/// halves, as JavaScript numbers can't hold 64 bits. When the set or a
/// variant changed, the shapes already loaded are drawn again with
/// them.
#[no_mangle]
#[wasm_error]
pub extern "C" fn kitchen_set_active(low: u32, high: u32) -> crate::error::Result<()> {
    let active = ((high as u64) << 32) | low as u64;
    let changed = ACTIVE.swap(active, Ordering::Relaxed) != active;
    if VARIANT_CHANGED.swap(false, Ordering::Relaxed) || changed {
        forget_rendered();
    }
    Ok(())
}

/// Sets the variant of the experiment at `index`. Send the variants
/// first, then the active set, which applies them.
#[no_mangle]
#[wasm_error]
pub extern "C" fn kitchen_set_variant(index: u32, variant: u8) -> crate::error::Result<()> {
    if index < MAX_EXPERIMENTS && get_variant(index) != variant {
        set_variant(index, variant);
        VARIANT_CHANGED.store(true, Ordering::Relaxed);
    }
    Ok(())
}

/// What an experiment keeps in an `Extension`.
pub trait Data: Any + Debug {
    fn clone_box(&self) -> Box<dyn Data>;
    fn equals(&self, other: &dyn Data) -> bool;
    fn as_any(&self) -> &dyn Any;
    fn as_any_mut(&mut self) -> &mut dyn Any;
}

impl<T: Any + Debug + Clone + PartialEq> Data for T {
    fn clone_box(&self) -> Box<dyn Data> {
        Box::new(self.clone())
    }

    fn equals(&self, other: &dyn Data) -> bool {
        other.as_any().downcast_ref::<T>() == Some(self)
    }

    fn as_any(&self) -> &dyn Any {
        self
    }

    fn as_any_mut(&mut self) -> &mut dyn Any {
        self
    }
}

/// The data experiments keep on a shape, a text or another extended
/// struct, by registry index.
/// Empty, it allocates nothing, so cloning a shape without experiment
/// data costs nothing more.
#[derive(Debug, Default)]
pub struct Extension {
    entries: Vec<(u32, Box<dyn Data>)>,
}

impl Extension {
    pub fn get<T: Any>(&self, index: u32) -> Option<&T> {
        self.entries
            .iter()
            .find(|(i, _)| *i == index)
            .and_then(|(_, data)| data.as_any().downcast_ref())
    }

    pub fn get_mut<T: Any>(&mut self, index: u32) -> Option<&mut T> {
        self.entries
            .iter_mut()
            .find(|(i, _)| *i == index)
            .and_then(|(_, data)| data.as_any_mut().downcast_mut())
    }

    pub fn set<T: Data>(&mut self, index: u32, data: T) {
        self.remove(index);
        self.entries.push((index, Box::new(data)));
    }

    pub fn remove(&mut self, index: u32) {
        self.entries.retain(|(i, _)| *i != index);
    }

    pub fn is_empty(&self) -> bool {
        self.entries.is_empty()
    }
}

impl Clone for Extension {
    fn clone(&self) -> Self {
        Self {
            entries: self
                .entries
                .iter()
                .map(|(index, data)| (*index, data.clone_box()))
                .collect(),
        }
    }
}

impl PartialEq for Extension {
    fn eq(&self, other: &Self) -> bool {
        self.entries.len() == other.entries.len()
            && self.entries.iter().all(|(index, data)| {
                other
                    .entries
                    .iter()
                    .any(|(i, other)| i == index && data.equals(other.as_ref()))
            })
    }
}

/// The active set is global: tests that change it, the experiments'
/// own included, take turns.
#[cfg(test)]
static TEST_LOCK: std::sync::Mutex<()> = std::sync::Mutex::new(());

/// For tests: makes the experiments at the registry indexes `active`
/// the active set, each with its first variant, until the returned
/// guard drops. Tests that hold it take turns.
#[cfg(test)]
pub fn with_active(active: &[u32]) -> std::sync::MutexGuard<'static, ()> {
    let guard = TEST_LOCK
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    set_active(active.iter().fold(0, |bits, index| bits | (1 << index)));
    for index in 0..MAX_EXPERIMENTS {
        set_variant(index, 0);
    }
    guard
}

#[cfg(test)]
mod tests;
