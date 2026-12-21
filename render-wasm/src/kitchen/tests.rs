use super::*;

// ---- A free function with two versions, at registry indexes 3 and 7

#[macros::overridable(target = "kitchen/tests.rs::label", versions(3 => first_label, 7 => second_label))]
fn label(name: &str) -> Vec<String> {
    vec![format!("core {name}")]
}

fn first_label(name: &str, next: fn(&str) -> Vec<String>, variant: u8) -> Vec<String> {
    let mut result = vec![format!("first {name} {variant}")];
    result.extend(next(name));
    result
}

fn second_label(name: &str, next: fn(&str) -> Vec<String>, _variant: u8) -> Vec<String> {
    let mut result = vec![format!("second {name}")];
    result.extend(next(name));
    result
}

#[test]
fn with_no_experiment_active_core_runs() {
    let _guard = with_active(&[]);
    assert_eq!(vec!["core a"], label("a"));
}

#[test]
fn an_active_version_runs_and_calls_core_through_next() {
    let _guard = with_active(&[7]);
    assert_eq!(vec!["second a", "core a"], label("a"));
}

#[test]
fn active_versions_chain_in_registry_order() {
    let _guard = with_active(&[3, 7]);
    assert_eq!(vec!["first a 0", "second a", "core a"], label("a"));
}

#[test]
fn an_experiment_that_overrides_nothing_here_leaves_core() {
    let _guard = with_active(&[5]);
    assert_eq!(vec!["core a"], label("a"));
}

#[test]
fn a_version_gets_its_variant() {
    let _guard = with_active(&[3]);
    set_variant(3, 2);
    assert_eq!(vec!["first a 2", "core a"], label("a"));
}

#[test]
fn the_export_sets_both_halves_of_the_active_set() {
    let _guard = with_active(&[]);
    kitchen_set_active(1 << 3, 1 << 1);
    assert!(is_active(3));
    assert!(is_active(33));
    assert!(!is_active(7));
}

#[test]
fn a_variant_sent_through_the_exports_reaches_versions() {
    let _guard = with_active(&[]);
    kitchen_set_variant(3, 1);
    kitchen_set_active(1 << 3, 0);
    assert_eq!(vec!["first a 1", "core a"], label("a"));
}

#[test]
fn a_variant_past_the_capacity_is_ignored() {
    let _guard = with_active(&[]);
    kitchen_set_variant(MAX_EXPERIMENTS, 1);
    assert_eq!(0, get_variant(MAX_EXPERIMENTS - 1));
}

// ---- Methods

#[derive(Debug, Default)]
struct Counter {
    count: u32,
    names: Vec<String>,
}

impl Counter {
    #[macros::overridable(target = "kitchen/tests.rs::Counter::add", versions(1 => double_add))]
    fn add(&mut self, amount: u32) -> u32 {
        self.count += amount;
        self.count
    }

    #[macros::overridable(target = "kitchen/tests.rs::Counter::starting_at", associated, versions(1 => starting_at_ten))]
    fn starting_at(count: u32) -> Self {
        Self {
            count,
            names: Vec::new(),
        }
    }

    #[macros::overridable(target = "kitchen/tests.rs::Counter::first_name", versions(1 => last_name))]
    fn first_name(&self) -> Option<&String> {
        self.names.first()
    }
}

fn double_add(this: &mut Counter, amount: u32, next: fn(&mut Counter, u32) -> u32, _: u8) -> u32 {
    next(this, amount * 2)
}

fn last_name(
    this: &Counter,
    _next: for<'b> fn(&'b Counter) -> Option<&'b String>,
    _: u8,
) -> Option<&String> {
    this.names.last()
}

fn starting_at_ten(count: u32, next: fn(u32) -> Counter, _: u8) -> Counter {
    next(count + 10)
}

#[test]
fn an_associated_function_with_no_receiver_dispatches_through_self() {
    {
        let _guard = with_active(&[]);
        assert_eq!(2, Counter::starting_at(2).count);
    }
    let _guard = with_active(&[1]);
    assert_eq!(12, Counter::starting_at(2).count);
}

#[test]
fn a_method_version_gets_the_receiver_first() {
    let _guard = with_active(&[1]);
    let mut counter = Counter::default();
    assert_eq!(4, counter.add(2));
    assert_eq!(4, counter.count);
}

#[test]
fn a_method_runs_core_with_no_experiment_active() {
    let _guard = with_active(&[]);
    let mut counter = Counter::default();
    assert_eq!(2, counter.add(2));
}

#[test]
fn a_method_can_return_a_borrow_of_its_receiver() {
    let counter = Counter {
        count: 0,
        names: vec!["a".to_string(), "b".to_string()],
    };
    {
        let _guard = with_active(&[]);
        assert_eq!(Some(&"a".to_string()), counter.first_name());
    }
    let _guard = with_active(&[1]);
    assert_eq!(Some(&"b".to_string()), counter.first_name());
}

// ---- Extension

#[derive(Debug, Clone, PartialEq)]
struct Tilt(f32);

#[test]
fn extension_keeps_data_by_index() {
    let mut extension = Extension::default();
    assert!(extension.is_empty());
    extension.set(2, Tilt(30.0));
    assert_eq!(Some(&Tilt(30.0)), extension.get::<Tilt>(2));
    assert_eq!(None, extension.get::<Tilt>(3));
    assert_eq!(None, extension.get::<u32>(2));
}

#[test]
fn extension_replaces_and_removes() {
    let mut extension = Extension::default();
    extension.set(2, Tilt(30.0));
    extension.set(2, Tilt(45.0));
    if let Some(tilt) = extension.get_mut::<Tilt>(2) {
        tilt.0 += 1.0;
    }
    assert_eq!(Some(&Tilt(46.0)), extension.get::<Tilt>(2));
    extension.remove(2);
    assert!(extension.is_empty());
}

#[test]
fn a_cloned_extension_is_equal_and_independent() {
    let mut extension = Extension::default();
    extension.set(2, Tilt(30.0));
    let mut copy = extension.clone();
    assert_eq!(extension, copy);
    copy.set(2, Tilt(10.0));
    assert_ne!(extension, copy);
    assert_eq!(Some(&Tilt(30.0)), extension.get::<Tilt>(2));
}

#[macros::overridable(target = "kitchen/tests.rs::exported_count", versions(1 => exported_count_plus))]
#[macros::wasm_error]
fn exported_count() -> crate::error::Result<u32> {
    Ok(1)
}

fn exported_count_plus(
    next: fn() -> crate::error::Result<u32>,
    _: u8,
) -> crate::error::Result<u32> {
    Ok(next()? + 1)
}

#[test]
fn an_export_that_traps_on_error_dispatches_with_its_result() {
    {
        let _guard = with_active(&[]);
        assert_eq!(1, exported_count());
    }
    let _guard = with_active(&[1]);
    assert_eq!(2, exported_count());
}
