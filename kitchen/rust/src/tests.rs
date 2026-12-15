use super::*;

fn files(entries: &[(&str, &str)]) -> BTreeMap<String, String> {
    entries
        .iter()
        .map(|(path, text)| (path.to_string(), text.to_string()))
        .collect()
}

fn target(file: &str, item: &str) -> Target {
    Target {
        file: file.to_string(),
        item: item.to_string(),
    }
}

fn version(index: u32, path: &str) -> Version {
    Version {
        index,
        path: path.to_string(),
    }
}

fn override_of(file: &str, item: &str, versions: Vec<Version>) -> Override {
    Override {
        target: target(file, item),
        versions,
    }
}

fn get_hash(files: &BTreeMap<String, String>, file: &str, item: &str) -> Lookup {
    hash(files, &[target(file, item)])
        .remove(&format!("{file}::{item}"))
        .unwrap()
}

const RENDER: &str = "\
use crate::shapes::Shape;

/// Orders the children.
fn sort_z_index(ids: Vec<u32>) -> Vec<u32> {
    ids
}

pub struct RenderState {
    pub scale: f32,
}

impl RenderState {
    pub fn render_shape_enter(&mut self, shape: &Shape) {
        let _ = shape;
    }

    fn private_step(&self) -> f32 {
        self.scale
    }
}

impl Default for RenderState {
    fn default() -> Self {
        Self { scale: 1.0 }
    }
}
";

#[test]
fn hash_is_the_sha_256_of_the_item_as_written() {
    let files = files(&[("render.rs", RENDER)]);
    let source =
        "/// Orders the children.\nfn sort_z_index(ids: Vec<u32>) -> Vec<u32> {\n    ids\n}";
    assert_eq!(
        Lookup::Hash(sha_256(source)),
        get_hash(&files, "render.rs", "sort_z_index")
    );
}

#[test]
fn hash_of_a_method_covers_the_method_only() {
    let files = files(&[("render.rs", RENDER)]);
    let source = "fn private_step(&self) -> f32 {\n        self.scale\n    }";
    assert_eq!(
        Lookup::Hash(sha_256(source)),
        get_hash(&files, "render.rs", "RenderState::private_step")
    );
}

#[test]
fn a_change_to_the_item_changes_its_hash() {
    let before = files(&[("render.rs", RENDER)]);
    let after = files(&[(
        "render.rs",
        &RENDER.replace("    ids\n", "    ids.into_iter().rev().collect()\n"),
    )]);
    assert_ne!(
        get_hash(&before, "render.rs", "sort_z_index"),
        get_hash(&after, "render.rs", "sort_z_index")
    );
}

#[test]
fn a_change_elsewhere_keeps_the_hash() {
    let before = files(&[("render.rs", RENDER)]);
    let after = files(&[(
        "render.rs",
        &RENDER.replace("self.scale\n", "self.scale * 2.0\n"),
    )]);
    assert_eq!(
        get_hash(&before, "render.rs", "sort_z_index"),
        get_hash(&after, "render.rs", "sort_z_index")
    );
}

#[test]
fn a_target_that_does_not_exist_has_a_problem() {
    let files = files(&[("render.rs", RENDER)]);
    assert_eq!(
        Lookup::Problem("render.rs has no RenderState::render_frame".to_string()),
        get_hash(&files, "render.rs", "RenderState::render_frame")
    );
    assert_eq!(
        Lookup::Problem("shapes.rs doesn't exist".to_string()),
        get_hash(&files, "shapes.rs", "Shape::new")
    );
}

#[test]
fn trait_methods_are_not_targets() {
    let files = files(&[("render.rs", RENDER)]);
    assert_eq!(
        Lookup::Problem("render.rs has no RenderState::default".to_string()),
        get_hash(&files, "render.rs", "RenderState::default")
    );
}

#[test]
fn a_target_found_twice_has_a_problem() {
    let text = "#[cfg(test)]\nfn step() {}\n#[cfg(not(test))]\nfn step() {}\n";
    let files = files(&[("render.rs", text)]);
    assert_eq!(
        Lookup::Problem("render.rs has 2 items named step".to_string()),
        get_hash(&files, "render.rs", "step")
    );
}

#[test]
fn a_function_in_an_inline_module_is_a_target() {
    let text = "mod inner {\n    fn step() {}\n}\n";
    let files = files(&[("render.rs", text)]);
    assert_eq!(
        Lookup::Hash(sha_256("fn step() {}")),
        get_hash(&files, "render.rs", "inner::step")
    );
}

#[test]
fn weave_marks_a_private_function_and_opens_it_to_the_crate() {
    let input = WeaveInput {
        files: files(&[("render.rs", RENDER)]),
        overrides: vec![override_of(
            "render.rs",
            "sort_z_index",
            vec![version(0, "crate::exp::tilt::sort_z_index")],
        )],
        ..Default::default()
    };
    let output = weave(&input);
    assert_eq!(Vec::<String>::new(), output.problems);
    assert!(output.files["render.rs"].contains(
        "/// Orders the children.\n\
         #[macros::overridable(target = \"render.rs::sort_z_index\", \
         versions(0 => crate::exp::tilt::sort_z_index))]\n\
         pub(crate) fn sort_z_index("
    ));
}

#[test]
fn weave_keeps_a_public_method_public() {
    let input = WeaveInput {
        files: files(&[("render.rs", RENDER)]),
        overrides: vec![override_of(
            "render.rs",
            "RenderState::render_shape_enter",
            vec![version(2, "crate::exp::mask_modes::render_shape_enter")],
        )],
        ..Default::default()
    };
    let output = weave(&input);
    assert!(output.files["render.rs"].contains(
        "    #[macros::overridable(target = \"render.rs::RenderState::render_shape_enter\", \
         versions(2 => crate::exp::mask_modes::render_shape_enter))]\n    \
         pub fn render_shape_enter("
    ));
}

#[test]
fn two_experiments_on_one_target_share_one_dispatcher_in_registry_order() {
    let input = WeaveInput {
        files: files(&[("render.rs", RENDER)]),
        overrides: vec![override_of(
            "render.rs",
            "sort_z_index",
            vec![
                version(1, "crate::exp::tilt::sort_z_index"),
                version(4, "crate::exp::layers::sort_z_index"),
            ],
        )],
        ..Default::default()
    };
    let output = weave(&input);
    assert!(output.files["render.rs"].contains(
        "versions(1 => crate::exp::tilt::sort_z_index, 4 => crate::exp::layers::sort_z_index)"
    ));
}

#[test]
fn a_target_listed_twice_is_a_problem() {
    let item = override_of(
        "render.rs",
        "sort_z_index",
        vec![version(0, "crate::exp::a::f")],
    );
    let input = WeaveInput {
        files: files(&[("render.rs", RENDER)]),
        overrides: vec![item.clone(), item],
        ..Default::default()
    };
    let output = weave(&input);
    assert_eq!(
        vec!["render.rs::sort_z_index is listed twice".to_string()],
        output.problems
    );
    assert!(output.files.is_empty());
}

#[test]
fn a_problem_leaves_every_file_as_it_was() {
    let input = WeaveInput {
        files: files(&[("render.rs", RENDER)]),
        overrides: vec![
            override_of(
                "render.rs",
                "sort_z_index",
                vec![version(0, "crate::exp::a::f")],
            ),
            override_of("render.rs", "missing", vec![version(0, "crate::exp::a::g")]),
        ],
        ..Default::default()
    };
    let output = weave(&input);
    assert_eq!(
        vec!["render.rs has no missing".to_string()],
        output.problems
    );
    assert!(output.files.is_empty());
}

#[test]
fn weave_opens_the_modules_that_lead_to_the_target() {
    let input = WeaveInput {
        files: files(&[
            ("main.rs", "mod render;\nmod shapes;\n"),
            ("render.rs", "mod strokes;\npub mod svg;\n"),
            ("render/strokes.rs", "fn to_paint() {}\n"),
        ]),
        overrides: vec![override_of(
            "render/strokes.rs",
            "to_paint",
            vec![version(0, "crate::exp::round_joins::to_paint")],
        )],
        ..Default::default()
    };
    let output = weave(&input);
    assert_eq!(Vec::<String>::new(), output.problems);
    assert_eq!(
        "pub(crate) mod render;\nmod shapes;\n",
        output.files["main.rs"]
    );
    assert_eq!(
        "pub(crate) mod strokes;\npub mod svg;\n",
        output.files["render.rs"]
    );
}

#[test]
fn weave_opens_an_inline_module_on_the_way() {
    let input = WeaveInput {
        files: files(&[("render.rs", "mod inner {\n    fn step() {}\n}\n")]),
        overrides: vec![override_of(
            "render.rs",
            "inner::step",
            vec![version(0, "crate::exp::a::step")],
        )],
        ..Default::default()
    };
    let output = weave(&input);
    assert!(output.files["render.rs"].starts_with("pub(crate) mod inner {\n"));
}

#[test]
fn weave_widens_a_visibility_narrower_than_the_crate() {
    let input = WeaveInput {
        files: files(&[("render.rs", "pub(super) fn step() {}\n")]),
        overrides: vec![override_of(
            "render.rs",
            "step",
            vec![version(0, "crate::exp::a::step")],
        )],
        ..Default::default()
    };
    let output = weave(&input);
    assert_eq!(
        "#[macros::overridable(target = \"render.rs::step\", versions(0 => crate::exp::a::step))]\n\
         pub(crate) fn step() {}\n",
        output.files["render.rs"]
    );
}

const SHAPES: &str = "\
pub struct Shape {
    pub id: u32,
}

impl Shape {
    pub fn new(id: u32) -> Self {
        Self { id }
    }

    pub fn copy(&self) -> Shape {
        Shape { id: self.id }
    }

    pub fn moved(&self) -> Self {
        Self { ..self.copy() }
    }

    pub fn id_of(shape: &Shape) -> u32 {
        let Shape { id } = shape;
        *id
    }
}

pub struct Other {
    pub id: u32,
}

impl Other {
    pub fn new() -> Self {
        Self { id: 0 }
    }
}
";

fn extension_input(files: BTreeMap<String, String>) -> WeaveInput {
    WeaveInput {
        files,
        extensions: vec![Extension {
            file: "shapes.rs".to_string(),
            name: "Shape".to_string(),
        }],
        field: "kitchen".to_string(),
        field_type: "crate::kitchen::Extension".to_string(),
        ..Default::default()
    }
}

#[test]
fn extension_adds_the_field_to_the_struct() {
    let output = weave(&extension_input(files(&[("shapes.rs", SHAPES)])));
    assert_eq!(Vec::<String>::new(), output.problems);
    assert!(output.files["shapes.rs"].starts_with(
        "pub struct Shape { #[allow(dead_code)] pub(crate) kitchen: crate::kitchen::Extension,\n"
    ));
}

#[test]
fn extension_fills_the_field_in_every_literal() {
    let output = weave(&extension_input(files(&[("shapes.rs", SHAPES)])));
    let text = &output.files["shapes.rs"];
    assert!(text.contains("Self { kitchen: ::core::default::Default::default(), id }"));
    assert!(text.contains("Shape { kitchen: ::core::default::Default::default(), id: self.id }"));
    assert!(text.contains("let Shape { kitchen: _, id } = shape;"));
}

#[test]
fn extension_leaves_literals_with_a_base_and_other_structs() {
    let output = weave(&extension_input(files(&[("shapes.rs", SHAPES)])));
    let text = &output.files["shapes.rs"];
    assert!(text.contains("Self { ..self.copy() }"));
    assert!(text.contains("pub struct Other {\n"));
    assert!(text.contains("        Self { id: 0 }"));
}

#[test]
fn extension_reaches_literals_in_other_files() {
    let output = weave(&extension_input(files(&[
        ("shapes.rs", SHAPES),
        (
            "render.rs",
            "fn make() -> Shape {\n    Shape { id: 1 }\n}\n",
        ),
    ])));
    assert!(output.files["render.rs"]
        .contains("Shape { kitchen: ::core::default::Default::default(), id: 1 }"));
}

#[test]
fn extension_of_a_missing_struct_is_a_problem() {
    let mut input = extension_input(files(&[("shapes.rs", "pub struct Other;\n")]));
    input.extensions[0].name = "Shape".to_string();
    let output = weave(&input);
    assert_eq!(
        vec!["shapes.rs has no struct Shape".to_string()],
        output.problems
    );
}

#[test]
fn woven_files_still_parse() {
    let mut input = extension_input(files(&[("shapes.rs", SHAPES), ("render.rs", RENDER)]));
    input.overrides = vec![
        override_of(
            "render.rs",
            "sort_z_index",
            vec![version(0, "crate::exp::a::f")],
        ),
        override_of(
            "render.rs",
            "RenderState::private_step",
            vec![version(0, "crate::exp::a::g")],
        ),
        override_of(
            "shapes.rs",
            "Shape::new",
            vec![version(0, "crate::exp::a::h")],
        ),
    ];
    let output = weave(&input);
    assert_eq!(Vec::<String>::new(), output.problems);
    for (file, text) in &output.files {
        assert!(
            syn::parse_file(text).is_ok(),
            "{file} doesn't parse:\n{text}"
        );
    }
}

const TEXT: &str = "\
/// A text.
#[derive(Clone)]
pub struct TextContent {
    pub size: f32,
    #[allow(dead_code)]
    layout: Vec<u8>,
    pub(super) version: u64,
}

mod presentation;

const LIMIT: f32 = 1.0;

impl TextContent {
    fn top(&self) -> f32 {
        0.0
    }
}
";

fn open(file: &str, item: &str) -> Target {
    target(file, item)
}

#[test]
fn an_open_struct_opens_its_fields_to_the_crate() {
    let input = WeaveInput {
        files: files(&[("text.rs", TEXT)]),
        opens: vec![open("text.rs", "TextContent")],
        ..Default::default()
    };
    let output = weave(&input);
    assert_eq!(Vec::<String>::new(), output.problems);
    let text = &output.files["text.rs"];
    assert!(text.contains("    pub size: f32,"));
    assert!(text.contains("    #[allow(dead_code)]\n    pub(crate) layout: Vec<u8>,"));
    assert!(text.contains("    pub(crate) version: u64,"));
}

#[test]
fn an_open_opens_modules_consts_and_methods() {
    let input = WeaveInput {
        files: files(&[("text.rs", TEXT)]),
        opens: vec![
            open("text.rs", "presentation"),
            open("text.rs", "LIMIT"),
            open("text.rs", "TextContent::top"),
        ],
        ..Default::default()
    };
    let output = weave(&input);
    assert_eq!(Vec::<String>::new(), output.problems);
    let text = &output.files["text.rs"];
    assert!(text.contains("\npub(crate) mod presentation;"));
    assert!(text.contains("\npub(crate) const LIMIT"));
    assert!(text.contains("    pub(crate) fn top(&self)"));
}

#[test]
fn an_open_of_a_missing_item_is_a_problem() {
    let input = WeaveInput {
        files: files(&[("text.rs", TEXT)]),
        opens: vec![open("text.rs", "Missing")],
        ..Default::default()
    };
    assert_eq!(
        vec!["text.rs has no Missing to open".to_string()],
        weave(&input).problems
    );
}

#[test]
fn an_open_of_an_override_target_adds_nothing() {
    let input = WeaveInput {
        files: files(&[("text.rs", TEXT)]),
        overrides: vec![override_of(
            "text.rs",
            "TextContent::top",
            vec![version(0, "crate::exp::warp::top")],
        )],
        opens: vec![open("text.rs", "TextContent::top")],
        ..Default::default()
    };
    let output = weave(&input);
    assert_eq!(Vec::<String>::new(), output.problems);
    assert!(output.files["text.rs"]
        .contains("versions(0 => crate::exp::warp::top))]\n    pub(crate) fn top("));
}
