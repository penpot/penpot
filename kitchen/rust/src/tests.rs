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
fn hash_of_a_trait_method_covers_the_method_only() {
    let files = files(&[("render.rs", RENDER)]);
    assert_eq!(
        Lookup::Hash(sha_256(
            "fn default() -> Self {\n        Self { scale: 1.0 }\n    }"
        )),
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

const TO_PATH: &str = "\
pub trait ToPath {
    fn to_path(&self, scale: f32) -> f32;
}

impl ToPath for Shape {
    fn to_path(&self, scale: f32) -> f32 {
        self.size * scale
    }
}
";

#[test]
fn weave_moves_a_trait_method_body_to_an_overridable_inherent_method() {
    let input = WeaveInput {
        files: files(&[("shapes.rs", TO_PATH)]),
        overrides: vec![override_of(
            "shapes.rs",
            "Shape::to_path",
            vec![version(3, "crate::exp::star::to_path")],
        )],
        ..Default::default()
    };
    let output = weave(&input);
    assert_eq!(Vec::<String>::new(), output.problems);
    assert_eq!(
        "\
pub trait ToPath {
    fn to_path(&self, scale: f32) -> f32;
}

impl ToPath for Shape {
    fn to_path(&self, scale: f32) -> f32 {
        Self::__kitchen_to_path(self, scale)
    }
}

// Kitchen: the body of `ToPath`'s `to_path`, so experiments can override it.
impl Shape {
    #[macros::overridable(target = \"shapes.rs::Shape::__kitchen_to_path\", \
versions(3 => crate::exp::star::to_path))]
    pub(crate) fn __kitchen_to_path(&self, scale: f32) -> f32 {
        self.size * scale
    }
}
",
        output.files["shapes.rs"]
    );
}

#[test]
fn a_trait_method_with_a_pattern_argument_has_a_problem() {
    let text = "impl ToPath for Shape {\n    fn to_path(&self, (a, b): (f32, f32)) -> f32 {\n        a + b\n    }\n}\n";
    let input = WeaveInput {
        files: files(&[("shapes.rs", text)]),
        overrides: vec![override_of(
            "shapes.rs",
            "Shape::to_path",
            vec![version(3, "crate::exp::star::to_path")],
        )],
        ..Default::default()
    };
    assert_eq!(
        vec!["shapes.rs: to_path takes an argument that isn't a plain name".to_string()],
        weave(&input).problems
    );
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
fn an_associated_function_with_no_receiver_is_marked_for_the_macro() {
    let text =
        "impl FontStore {\n    pub fn try_new() -> Result<Self> {\n        todo!()\n    }\n}\n";
    let input = WeaveInput {
        files: files(&[("render/fonts.rs", text)]),
        overrides: vec![override_of(
            "render/fonts.rs",
            "FontStore::try_new",
            vec![version(3, "crate::exp::motion::try_new")],
        )],
        ..Default::default()
    };
    let output = weave(&input);
    assert!(output.files["render/fonts.rs"].contains(
        "#[macros::overridable(target = \"render/fonts.rs::FontStore::try_new\", \
         associated, versions(3 => crate::exp::motion::try_new))]"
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

// ---- Shape types

const SHAPE_TYPES: &str = "\
#[derive(Debug, Clone, PartialEq)]
pub enum Type {
    Rect(Rect),
    Circle,
}

impl Type {
    pub fn corners(&self) -> u8 {
        match self {
            Self::Rect(_) => 4,
            Self::Circle => 0,
        }
    }

    pub fn is_rect(&self) -> bool {
        match self {
            Type::Rect(_) => true,
            _ => false,
        }
    }
}

pub fn describe(shape_type: &Type, scale: f32) -> u8 {
    match (shape_type, scale > 1.0) {
        (Type::Rect(_), true) => 1,
        (Type::Rect(_), false) => 2,
        (crate::shapes::Type::Circle, _) => 3,
    }
}

pub fn get_size(value: u8) -> u8 {
    match value {
        0 => 1,
        n => n,
    }
}
";

const RAW: &str = "\
use crate::shapes::Type;

#[repr(u8)]
pub enum RawShapeType {
    Rect = 0,
    Circle = 1
}

impl From<RawShapeType> for Type {
    fn from(value: RawShapeType) -> Self {
        match value {
            RawShapeType::Rect => Type::Rect(Rect::default()),
            RawShapeType::Circle => Type::Circle,
        }
    }
}

pub fn name(value: RawShapeType) -> &'static str {
    match value {
        RawShapeType::Rect => \"rect\",
        RawShapeType::Circle => \"circle\",
    }
}
";

fn weave_star() -> WeaveOutput {
    weave(&WeaveInput {
        files: files(&[("shapes.rs", SHAPE_TYPES), ("wasm/shapes/mod.rs", RAW)]),
        variants: vec![Variant {
            name: "ExpStarStar".to_string(),
            data: "crate::exp::star::Star".to_string(),
        }],
        type_enum: Some(target("shapes.rs", "Type")),
        raw_enum: Some(target("wasm/shapes/mod.rs", "RawShapeType")),
        ..WeaveInput::default()
    })
}

#[test]
fn a_shape_type_adds_a_variant_with_its_data() {
    let output = weave_star();
    assert_eq!(output.problems, Vec::<String>::new());
    assert!(output.files["shapes.rs"]
        .contains("    Circle,\n    ExpStarStar(crate::exp::star::Star),\n}"));
}

#[test]
fn a_shape_type_adds_a_raw_value_after_core_ones() {
    let output = weave_star();
    assert!(output.files["wasm/shapes/mod.rs"].contains("    Circle = 1,\n    ExpStarStar = 2,\n}"));
}

#[test]
fn a_shape_type_reports_its_raw_value() {
    let output = weave_star();
    assert_eq!(
        output.values,
        BTreeMap::from([("ExpStarStar".to_string(), 2)])
    );
}

#[test]
fn a_shape_type_converts_from_its_raw_value() {
    let output = weave_star();
    assert!(output.files["wasm/shapes/mod.rs"].contains(
        "RawShapeType::ExpStarStar => Type::ExpStarStar(::core::default::Default::default()),"
    ));
}

#[test]
fn matches_that_list_every_variant_get_an_arm_that_panics() {
    let output = weave_star();
    let shapes = &output.files["shapes.rs"];
    let raw = &output.files["wasm/shapes/mod.rs"];
    let arm = "_ => panic!(\"kitchen: shape type not handled\"),";
    // `corners`, with `Self::`, and `describe`, on a tuple
    assert_eq!(shapes.matches(arm).count(), 2);
    // `name`, which doesn't build a shape type
    assert_eq!(raw.matches(arm).count(), 1);
}

#[test]
fn matches_with_a_catch_all_or_on_other_values_stay() {
    let output = weave_star();
    let shapes = &output.files["shapes.rs"];
    assert!(
        shapes.contains("            Type::Rect(_) => true,\n            _ => false,\n        }")
    );
    assert!(shapes.contains("        0 => 1,\n        n => n,\n    }"));
}

#[test]
fn woven_shape_types_still_parse() {
    let output = weave_star();
    for (file, text) in &output.files {
        assert!(syn::parse_file(text).is_ok(), "{file} doesn't parse");
    }
}

#[test]
fn shape_types_without_the_enums_are_a_problem() {
    let output = weave(&WeaveInput {
        files: files(&[("shapes.rs", SHAPE_TYPES)]),
        variants: vec![Variant {
            name: "ExpStarStar".to_string(),
            data: "Star".to_string(),
        }],
        type_enum: Some(target("shapes.rs", "Type")),
        raw_enum: Some(target("wasm/shapes/mod.rs", "RawShapeType")),
        ..WeaveInput::default()
    });
    assert_eq!(output.problems, vec!["wasm/shapes/mod.rs doesn't exist"]);
    assert!(output.files.is_empty());
}

// ---- Listing items

fn list(text: &str) -> Vec<(String, String, usize, usize)> {
    items(&files(&[("render.rs", text)]))
        .remove("render.rs")
        .unwrap()
        .unwrap()
        .into_iter()
        .map(|item| (item.item, item.kind, item.start, item.end))
        .collect()
}

#[test]
fn items_lists_functions_methods_and_types_in_file_order() {
    let listed = list(RENDER);
    let names: Vec<(&str, &str)> = listed
        .iter()
        .map(|(item, kind, _, _)| (item.as_str(), kind.as_str()))
        .collect();
    assert_eq!(
        names,
        vec![
            ("sort_z_index", "fn"),
            ("RenderState", "struct"),
            ("RenderState::render_shape_enter", "method"),
            ("RenderState::private_step", "method"),
            ("RenderState::default", "trait-method"),
        ]
    );
}

#[test]
fn items_keep_the_source_and_lines_as_written() {
    let text = "/// Doc.\nfn f() -> u32 {\n    1\n}\n";
    let listed = items(&files(&[("a.rs", text)]))
        .remove("a.rs")
        .unwrap()
        .unwrap();
    assert_eq!(listed.len(), 1);
    assert_eq!(listed[0].start, 1);
    assert_eq!(listed[0].end, 4);
    assert_eq!(listed[0].source, "/// Doc.\nfn f() -> u32 {\n    1\n}");
}

#[test]
fn items_agree_with_hash() {
    let text = "fn f() -> u32 {\n    1\n}\n";
    let entries = files(&[("a.rs", text)]);
    let listed = items(&entries).remove("a.rs").unwrap().unwrap();
    assert_eq!(
        get_hash(&entries, "a.rs", "f"),
        Lookup::Hash(sha_256(&listed[0].source))
    );
}

#[test]
fn items_name_inline_modules_macros_and_macro_calls() {
    let text = "\
mod inner {
    pub fn f() {}
}
macro_rules! twice { ($e:expr) => { $e; $e }; }
thread_local! { static A: u32 = 1; }
thread_local! { static B: u32 = 2; }
const LIMIT: u32 = 3;
use std::fmt;
";
    let names: Vec<(String, String)> = list(text)
        .into_iter()
        .map(|(item, kind, _, _)| (item, kind))
        .collect();
    let expected: Vec<(String, String)> = [
        ("inner::f", "fn"),
        ("twice", "macro"),
        ("thread_local!1", "macro-call"),
        ("thread_local!2", "macro-call"),
        ("LIMIT", "const"),
    ]
    .iter()
    .map(|(a, b)| (a.to_string(), b.to_string()))
    .collect();
    assert_eq!(names, expected);
}

#[test]
fn items_report_a_file_that_doesnt_parse() {
    let listed = items(&files(&[("a.rs", "fn f( {")]))
        .remove("a.rs")
        .unwrap();
    assert!(listed.unwrap_err().starts_with("a.rs doesn't parse"));
}

#[test]
fn extension_of_a_copy_struct_is_a_problem() {
    let mut input = extension_input(files(&[(
        "shapes/groups.rs",
        "#[derive(Debug, Clone, Copy, PartialEq, Default)]\npub struct Group {\n    pub masked: bool,\n}\n",
    )]));
    input.extensions[0] = Extension {
        file: "shapes/groups.rs".to_string(),
        name: "Group".to_string(),
    };
    let output = weave(&input);
    assert_eq!(
        vec!["Group in shapes/groups.rs derives Copy, so it can't hold experiment data: keep it on the shape".to_string()],
        output.problems
    );
}

#[test]
fn extension_of_a_clone_struct_in_another_file() {
    let mut input = extension_input(files(&[(
        "shapes/strokes.rs",
        "#[derive(Debug, Clone, PartialEq)]\npub struct Stroke {\n    pub width: f32,\n}\n\nfn make() -> Stroke {\n    Stroke { width: 1. }\n}\n",
    )]));
    input.extensions[0] = Extension {
        file: "shapes/strokes.rs".to_string(),
        name: "Stroke".to_string(),
    };
    let output = weave(&input);
    assert_eq!(Vec::<String>::new(), output.problems);
    assert!(output.files["shapes/strokes.rs"]
        .contains("Stroke { kitchen: ::core::default::Default::default(), width: 1. }"));
}

// ---- Replacements

fn replacement_of(text: &str, item: &str) -> Result<String, String> {
    replacement(&ReplacementInput {
        file: "render.rs".to_string(),
        text: text.to_string(),
        item: item.to_string(),
        name: "draw_motion".to_string(),
    })
}

#[test]
fn a_method_becomes_a_function_taking_its_receiver_first() {
    let text = "impl RenderState {\n    pub fn draw(&mut self, shape: &Shape, scale: f32) -> Rect {\n        self.cache.clear();\n        Self::measure(shape, scale)\n    }\n}\n";
    assert_eq!(
        replacement_of(text, "RenderState::draw"),
        Ok("#[allow(clippy::too_many_arguments)]\npub(crate) fn draw_motion(this: &mut RenderState, shape: &Shape, scale: f32, _next: fn(&mut RenderState, &Shape, f32) -> Rect, _variant: u8) -> Rect {\n        this.cache.clear();\n        RenderState::measure(shape, scale)\n    }".to_string())
    );
}

#[test]
fn a_function_keeps_its_lifetimes() {
    let text = "fn draw<'a>(shapes: &'a [Shape], self_scale: f32) -> &'a Shape {\n    use self::inner::f;\n    &shapes[0]\n}\n";
    assert_eq!(
        replacement_of(text, "draw"),
        Ok("#[allow(clippy::too_many_arguments)]\npub(crate) fn draw_motion<'a>(shapes: &'a [Shape], self_scale: f32, _next: for<'a> fn(&'a [Shape], f32) -> &'a Shape, _variant: u8) -> &'a Shape {\n    use self::inner::f;\n    &shapes[0]\n}".to_string())
    );
}

#[test]
fn an_associated_function_names_its_type_for_self() {
    let text = "impl FontStore {\n    pub fn try_new(scale: f32) -> Result<Self> {\n        Ok(Self { scale })\n    }\n}\n";
    assert_eq!(
        replacement_of(text, "FontStore::try_new"),
        Ok("#[allow(clippy::too_many_arguments)]\npub(crate) fn draw_motion(scale: f32, _next: fn(f32) -> Result<FontStore>, _variant: u8) -> Result<FontStore> {\n        Ok(FontStore { scale })\n    }".to_string())
    );
}

#[test]
fn what_no_function_pointer_can_stand_for_is_refused() {
    assert!(replacement_of("fn draw<T: Into<f32>>(x: T) {}\n", "draw")
        .unwrap_err()
        .contains("generic"));
    assert!(replacement_of(
        "impl State {\n    fn shape(&self) -> &Shape { &self.shape }\n}\n",
        "State::shape"
    )
    .unwrap_err()
    .contains("returns a borrow"));
    assert!(replacement_of(
        "impl Default for State {\n    fn default() -> Self { State }\n}\n",
        "State::default"
    )
    .unwrap_err()
    .contains("trait method"));
}

#[test]
fn the_override_goes_above_the_items_other_attributes_and_below_its_docs() {
    let text = "/// Sets it.\n#[no_mangle]\n#[wasm_error]\nextern \"C\" fn set_it() -> Result<()> {\n    Ok(())\n}\n";
    let input = WeaveInput {
        files: files(&[("main.rs", text)]),
        overrides: vec![override_of(
            "main.rs",
            "set_it",
            vec![version(2, "crate::exp::motion::set_it")],
        )],
        ..Default::default()
    };
    let output = weave(&input);
    assert_eq!(
        "/// Sets it.\n\
         #[macros::overridable(target = \"main.rs::set_it\", versions(2 => crate::exp::motion::set_it))]\n\
         #[no_mangle]\n#[wasm_error]\npub(crate) extern \"C\" fn set_it() -> Result<()> {\n    Ok(())\n}\n",
        output.files["main.rs"]
    );
}
