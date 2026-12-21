// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at http://mozilla.org/MPL/2.0/.
//
// Copyright (c) KALEIDOS SUBSIDIARY SL

//! Reads and weaves the Rust sources of the renderer for the Kitchen
//! weaver, which is Clojure and can't parse Rust.
//!
//! A target names an item by its file, relative to `render-wasm/src`,
//! and its path inside that file: `sort_z_index` for a free function,
//! `RenderState::render_shape_enter` for a method of an inherent
//! `impl`, `inner::f` for a function in an inline module.
//!
//! Weaving only inserts or replaces text, so everything else in a file
//! stays as written. `items` lists what a file holds, so a tool can
//! compare two versions of the renderer item by item.

use std::collections::{BTreeMap, BTreeSet};

use proc_macro2::LineColumn;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use syn::spanned::Spanned;
use syn::visit::Visit;

/// An item an override replaces.
#[derive(Debug, Clone, PartialEq, Eq, PartialOrd, Ord, Serialize, Deserialize)]
pub struct Target {
    pub file: String,
    pub item: String,
}

/// An experiment's version of a target: the experiment's index in
/// registry order and the path of its function.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Version {
    pub index: u32,
    pub path: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Override {
    pub target: Target,
    pub versions: Vec<Version>,
}

/// A shape type an experiment adds: a variant of the renderer's shape
/// type enum, holding the experiment's own struct (`data`), and a value
/// of the raw enum the frontend sends.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Variant {
    pub name: String,
    pub data: String,
}

/// A struct that gets the extension field.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Extension {
    pub file: String,
    pub name: String,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct WeaveInput {
    /// Every Rust file of the crate, by path relative to its `src`.
    pub files: BTreeMap<String, String>,
    pub overrides: Vec<Override>,
    pub extensions: Vec<Extension>,
    /// Items experiments read that core keeps to its module: each is
    /// opened to the crate, a struct with its fields.
    #[serde(default)]
    pub opens: Vec<Target>,
    /// Shape types experiments add, in registry order.
    #[serde(default)]
    pub variants: Vec<Variant>,
    /// The renderer's shape type enum, which gets a variant per shape
    /// type.
    #[serde(default)]
    pub type_enum: Option<Target>,
    /// The raw enum the frontend sends the shape type with, which gets
    /// a value per shape type, after core's.
    #[serde(default)]
    pub raw_enum: Option<Target>,
    /// The name of the field the extensions add.
    #[serde(default = "default_field")]
    pub field: String,
    /// The type of that field.
    #[serde(default = "default_field_type")]
    pub field_type: String,
}

fn default_field() -> String {
    "kitchen".to_string()
}

fn default_field_type() -> String {
    "crate::kitchen::Extension".to_string()
}

#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct WeaveOutput {
    /// The files weaving changed, with their new text.
    pub files: BTreeMap<String, String>,
    pub problems: Vec<String>,
    /// The raw values given to the shape types experiments add, by
    /// variant name.
    #[serde(default)]
    pub values: BTreeMap<String, u64>,
}

/// The result of looking a target up: its hash, or why it has none.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Lookup {
    Hash(String),
    Problem(String),
}

// ---- Text positions

struct Lines {
    starts: Vec<usize>,
}

impl Lines {
    fn new(text: &str) -> Self {
        let mut starts = vec![0];
        starts.extend(text.match_indices('\n').map(|(i, _)| i + 1));
        Self { starts }
    }

    /// The byte offset of a span position: lines count from 1, columns
    /// in characters from 0.
    fn offset(&self, text: &str, position: LineColumn) -> usize {
        let start = self.starts[position.line - 1];
        text[start..]
            .char_indices()
            .nth(position.column)
            .map_or(text.len(), |(i, _)| start + i)
    }

    fn indent<'a>(&self, text: &'a str, offset: usize) -> &'a str {
        let start = text[..offset].rfind('\n').map_or(0, |i| i + 1);
        let line = &text[start..offset];
        &line[..line.len() - line.trim_start().len()]
    }
}

fn sha_256(text: &str) -> String {
    Sha256::digest(text.as_bytes())
        .iter()
        .map(|byte| format!("{byte:02x}"))
        .collect()
}

// ---- Finding items

/// A function found for a target: the byte range of its source, where
/// its visibility starts or would start, and its visibility.
struct Found {
    start: usize,
    end: usize,
    head: usize,
    /// Where the item's first attribute that isn't a doc comment starts:
    /// the override's attribute goes above it, so that attribute macros
    /// such as `#[wasm_error]` wrap the dispatcher the macro writes, not
    /// core's function before the macro sees it.
    attributes: Option<usize>,
    vis: syn::Visibility,
    /// Whether the item is an associated function with no receiver,
    /// which the macro can't tell from a free function.
    associated: bool,
}

fn type_name(ty: &syn::Type) -> Option<String> {
    match ty {
        syn::Type::Path(path) => path.path.segments.last().map(|s| s.ident.to_string()),
        _ => None,
    }
}

fn find_in<'a>(items: &'a [syn::Item], path: &[&str], found: &mut Vec<FoundItem<'a>>) {
    match path {
        [name] => {
            for item in items {
                if let syn::Item::Fn(function) = item {
                    if function.sig.ident == name {
                        found.push(FoundItem::Fn(function));
                    }
                }
            }
        }
        [first, rest @ ..] => {
            for item in items {
                match item {
                    syn::Item::Mod(module) if module.ident == first => {
                        if let Some((_, items)) = &module.content {
                            find_in(items, rest, found);
                        }
                    }
                    syn::Item::Impl(block)
                        if rest.len() == 1
                            && type_name(&block.self_ty).as_deref() == Some(first) =>
                    {
                        for member in &block.items {
                            if let syn::ImplItem::Fn(method) = member {
                                if method.sig.ident == rest[0] {
                                    found.push(match block.trait_ {
                                        None => FoundItem::Method(method),
                                        Some(_) => FoundItem::TraitMethod(block, method),
                                    });
                                }
                            }
                        }
                    }
                    _ => {}
                }
            }
        }
        [] => {}
    }
}

enum FoundItem<'a> {
    Fn(&'a syn::ItemFn),
    Method(&'a syn::ImplItemFn),
    /// A method of a trait impl.
    TraitMethod(&'a syn::ItemImpl, &'a syn::ImplItemFn),
}

/// The name of the inherent method a trait method's body moves to.
fn get_moved_name(method: &syn::ImplItemFn) -> String {
    format!("__kitchen_{}", method.sig.ident)
}

/// The edits that move the body of the trait method `method` of `block`
/// to an inherent method of the same type, and make the trait method
/// call it: a trait impl can only hold the trait's items, and the
/// override's dispatch adds items next to the function it wraps.
fn move_edits(
    text: &str,
    lines: &Lines,
    block: &syn::ItemImpl,
    method: &syn::ImplItemFn,
) -> Result<Vec<Edit>, String> {
    let name = get_moved_name(method);
    let offset = |span: proc_macro2::Span| lines.offset(text, span.start());
    let end = |span: proc_macro2::Span| lines.offset(text, span.end());

    let mut args = Vec::new();
    for input in &method.sig.inputs {
        match input {
            syn::FnArg::Receiver(_) => args.push("self".to_string()),
            syn::FnArg::Typed(typed) => match &*typed.pat {
                syn::Pat::Ident(pat) if pat.by_ref.is_none() && pat.subpat.is_none() => {
                    args.push(pat.ident.to_string())
                }
                _ => {
                    return Err(format!(
                        "{} takes an argument that isn't a plain name",
                        method.sig.ident
                    ))
                }
            },
        }
    }

    let sig = &text[offset(method.sig.span())..offset(method.block.span())];
    let sig = sig.replacen(
        &format!("fn {}", method.sig.ident),
        &format!("fn {name}"),
        1,
    );
    let body = &text[offset(method.block.span())..end(method.block.span())];
    let span_text = |span: proc_macro2::Span| &text[offset(span)..end(span)];
    let generics = match (&block.generics.lt_token, &block.generics.gt_token) {
        (Some(lt), Some(gt)) => &text[offset(lt.span())..end(gt.span())],
        _ => "",
    };
    let where_clause = block
        .generics
        .where_clause
        .as_ref()
        .map_or(String::new(), |clause| {
            format!(" {}", span_text(clause.span()))
        });
    let trait_path = span_text(block.trait_.as_ref().expect("a trait impl").1.span());
    let self_ty = &text[offset(block.self_ty.span())..end(block.self_ty.span())];
    let indent = lines.indent(text, offset(method.sig.span()));
    let call = format!(
        "{{\n{indent}    Self::{name}({})\n{indent}}}",
        args.join(", ")
    );
    let open = format!(
        "\n\n// Kitchen: the body of `{}`'s `{}`, so experiments can override it.\n\
         impl{generics} {self_ty}{where_clause} {{\n",
        trait_path, method.sig.ident,
    );
    Ok(vec![
        Edit {
            start: offset(method.block.span()),
            end: end(method.block.span()),
            text: call,
        },
        Edit {
            start: end(block.span()),
            end: end(block.span()),
            text: format!("{open}    {sig}{body}\n}}"),
        },
    ])
}

/// Moves the body of each trait method `overrides` target to an
/// inherent method (see `move_edits`), and points the target at it.
/// Returns the files and overrides the rest of the weave works on.
fn move_trait_methods(
    input: &WeaveInput,
    problems: &mut Vec<String>,
) -> (BTreeMap<String, String>, Vec<Override>) {
    let mut files = input.files.clone();
    let mut overrides = input.overrides.clone();
    for item in &mut overrides {
        let target = &item.target;
        let Some(text) = files.get(&target.file) else {
            continue;
        };
        let Ok(ast) = parse(&target.file, text) else {
            continue;
        };
        let path: Vec<&str> = target.item.split("::").collect();
        let mut found = Vec::new();
        find_in(&ast.items, &path, &mut found);
        if let [FoundItem::TraitMethod(block, method)] = found.as_slice() {
            match move_edits(text, &Lines::new(text), block, method) {
                Ok(edits) => {
                    let moved = apply(text, edits);
                    let name = get_moved_name(method);
                    let owner = path[..path.len() - 1].join("::");
                    files.insert(target.file.clone(), moved);
                    item.target.item = format!("{owner}::{name}");
                }
                Err(problem) => problems.push(format!("{}: {problem}", target.file)),
            }
        }
    }
    (files, overrides)
}

fn parse(file: &str, text: &str) -> Result<syn::File, String> {
    syn::parse_file(text).map_err(|error| format!("{file} doesn't parse: {error}"))
}

fn find(target: &Target, text: &str, ast: &syn::File) -> Result<Found, String> {
    let path: Vec<&str> = target.item.split("::").collect();
    let mut found = Vec::new();
    find_in(&ast.items, &path, &mut found);
    let lines = Lines::new(text);
    let range = |span: proc_macro2::Span| {
        (
            lines.offset(text, span.start()),
            lines.offset(text, span.end()),
        )
    };
    match found.as_slice() {
        [] => Err(format!("{} has no {}", target.file, target.item)),
        [item] => {
            let (span, head_span, vis, attrs) = match item {
                FoundItem::Fn(function) => (
                    function.span(),
                    head_span(&function.vis, &function.sig),
                    function.vis.clone(),
                    &function.attrs,
                ),
                FoundItem::Method(method) => (
                    method.span(),
                    head_span(&method.vis, &method.sig),
                    method.vis.clone(),
                    &method.attrs,
                ),
                FoundItem::TraitMethod(_, method) => (
                    method.span(),
                    method.sig.span(),
                    syn::Visibility::Inherited,
                    &method.attrs,
                ),
            };
            let attributes = attrs
                .iter()
                .find(|attr| !attr.path().is_ident("doc"))
                .map(|attr| lines.offset(text, attr.span().start()));
            let (start, end) = range(span);
            Ok(Found {
                start,
                end,
                head: lines.offset(text, head_span.start()),
                attributes,
                vis,
                associated: match item {
                    FoundItem::Fn(_) => false,
                    FoundItem::Method(method) | FoundItem::TraitMethod(_, method) => {
                        method.sig.receiver().is_none()
                    }
                },
            })
        }
        many => Err(format!(
            "{} has {} items named {}",
            target.file,
            many.len(),
            target.item
        )),
    }
}

fn head_span(vis: &syn::Visibility, sig: &syn::Signature) -> proc_macro2::Span {
    match vis {
        syn::Visibility::Inherited => sig.span(),
        _ => vis.span(),
    }
}

/// Returns the hash of each target's source, as written, or why it has
/// none.
pub fn hash(files: &BTreeMap<String, String>, targets: &[Target]) -> BTreeMap<String, Lookup> {
    let mut asts = BTreeMap::new();
    targets
        .iter()
        .map(|target| {
            let key = format!("{}::{}", target.file, target.item);
            let lookup = match files.get(&target.file) {
                None => Lookup::Problem(format!("{} doesn't exist", target.file)),
                Some(text) => {
                    let ast = asts
                        .entry(target.file.clone())
                        .or_insert_with(|| parse(&target.file, text));
                    match ast {
                        Err(problem) => Lookup::Problem(problem.clone()),
                        Ok(ast) => match find(target, text, ast) {
                            Ok(found) => Lookup::Hash(sha_256(&text[found.start..found.end])),
                            Err(problem) => Lookup::Problem(problem),
                        },
                    }
                }
            };
            (key, lookup)
        })
        .collect()
}

// ---- Listing items

/// An item of a file, as `items` lists it.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct Item {
    /// Its path in the file, as a target names it. A macro call has
    /// no name: it gets its macro's name, `!` and its place among the
    /// file's calls of that macro, as in `thread_local!1`.
    pub item: String,
    /// `fn`, `method` and `trait-method` are what an override can
    /// replace. The rest: `struct`, `enum`, `union`, `trait`, `type`,
    /// `const`, `static`, `macro` (a `macro_rules!`) and `macro-call`.
    pub kind: String,
    /// The lines it spans, counted from 1.
    pub start: usize,
    pub end: usize,
    /// Its source, as written.
    pub source: String,
}

fn get_kind(item: &syn::Item) -> Option<(String, &'static str)> {
    match item {
        syn::Item::Fn(function) => Some((function.sig.ident.to_string(), "fn")),
        syn::Item::Struct(value) => Some((value.ident.to_string(), "struct")),
        syn::Item::Enum(value) => Some((value.ident.to_string(), "enum")),
        syn::Item::Union(value) => Some((value.ident.to_string(), "union")),
        syn::Item::Trait(value) => Some((value.ident.to_string(), "trait")),
        syn::Item::Type(value) => Some((value.ident.to_string(), "type")),
        syn::Item::Const(value) => Some((value.ident.to_string(), "const")),
        syn::Item::Static(value) => Some((value.ident.to_string(), "static")),
        syn::Item::Macro(value) => value
            .ident
            .as_ref()
            .map(|ident| (ident.to_string(), "macro")),
        _ => None,
    }
}

fn get_macro_name(item: &syn::ItemMacro) -> String {
    item.mac
        .path
        .segments
        .last()
        .map_or_else(String::new, |segment| segment.ident.to_string())
}

struct Lister<'a> {
    text: &'a str,
    lines: Lines,
    calls: BTreeMap<String, usize>,
    found: Vec<Item>,
}

impl Lister<'_> {
    fn push(&mut self, item: String, kind: &str, span: proc_macro2::Span) {
        let start = self.lines.offset(self.text, span.start());
        let end = self.lines.offset(self.text, span.end());
        self.found.push(Item {
            item,
            kind: kind.to_string(),
            start: span.start().line,
            end: span.end().line,
            source: self.text[start..end].to_string(),
        });
    }

    fn list(&mut self, items: &[syn::Item], prefix: &str) {
        for item in items {
            match item {
                syn::Item::Mod(module) => {
                    if let Some((_, inner)) = &module.content {
                        self.list(inner, &format!("{prefix}{}::", module.ident));
                    }
                }
                syn::Item::Impl(block) => {
                    let Some(name) = type_name(&block.self_ty) else {
                        continue;
                    };
                    let kind = if block.trait_.is_some() {
                        "trait-method"
                    } else {
                        "method"
                    };
                    for member in &block.items {
                        if let syn::ImplItem::Fn(method) = member {
                            let path = format!("{prefix}{name}::{}", method.sig.ident);
                            self.push(path, kind, method.span());
                        }
                    }
                }
                syn::Item::Macro(call) if call.ident.is_none() => {
                    let name = get_macro_name(call);
                    let count = self.calls.entry(name.clone()).or_insert(0);
                    *count += 1;
                    let path = format!("{prefix}{name}!{count}");
                    self.push(path, "macro-call", call.span());
                }
                other => {
                    if let Some((name, kind)) = get_kind(other) {
                        self.push(format!("{prefix}{name}"), kind, other.span());
                    }
                }
            }
        }
    }
}

/// Returns every item of each file that a change can touch, in file
/// order: functions, methods, types, constants, statics and macros.
/// `use` lines, `extern crate` and empty modules are left out.
pub fn items(files: &BTreeMap<String, String>) -> BTreeMap<String, Result<Vec<Item>, String>> {
    files
        .iter()
        .map(|(file, text)| {
            let listed = parse(file, text).map(|ast| {
                let mut lister = Lister {
                    text,
                    lines: Lines::new(text),
                    calls: BTreeMap::new(),
                    found: Vec::new(),
                };
                lister.list(&ast.items, "");
                lister.found
            });
            (file.clone(), listed)
        })
        .collect()
}

// ---- Weaving

/// Text to insert at a byte offset, or to put in place of a range.
#[derive(Debug)]
struct Edit {
    start: usize,
    end: usize,
    text: String,
}

fn apply(text: &str, mut edits: Vec<Edit>) -> String {
    edits.sort_by(|a, b| (b.start, b.end, &b.text).cmp(&(a.start, a.end, &a.text)));
    edits.dedup_by(|a, b| (a.start, a.end, &a.text) == (b.start, b.end, &b.text));
    let mut result = text.to_string();
    for edit in edits {
        result.replace_range(edit.start..edit.end, &edit.text);
    }
    result
}

fn is_crate_visible(vis: &syn::Visibility) -> bool {
    match vis {
        syn::Visibility::Public(_) => true,
        syn::Visibility::Restricted(restricted) => {
            restricted.in_token.is_none() && restricted.path.is_ident("crate")
        }
        syn::Visibility::Inherited => false,
    }
}

fn format_attribute(target: &Target, versions: &[Version], associated: bool) -> String {
    let versions = versions
        .iter()
        .map(|version| format!("{} => {}", version.index, version.path))
        .collect::<Vec<_>>()
        .join(", ");
    format!(
        "#[macros::overridable(target = \"{}::{}\", {}versions({}))]",
        target.file,
        target.item,
        if associated { "associated, " } else { "" },
        versions
    )
}

fn override_edits(text: &str, found: &Found, attribute: String) -> Vec<Edit> {
    let lines = Lines::new(text);
    let indent = lines.indent(text, found.head);
    let lead = format!("{attribute}\n{indent}");
    if let Some(start) = found.attributes {
        let mut edits = vec![Edit {
            start,
            end: start,
            text: lead,
        }];
        let vis = match &found.vis {
            syn::Visibility::Inherited => Some((found.head, found.head, "pub(crate) ")),
            vis if is_crate_visible(vis) => None,
            vis => Some((
                found.head,
                lines.offset(text, vis.span().end()),
                "pub(crate)",
            )),
        };
        edits.extend(vis.map(|(start, end, text)| Edit {
            start,
            end,
            text: text.to_string(),
        }));
        return edits;
    }
    match &found.vis {
        syn::Visibility::Inherited => vec![Edit {
            start: found.head,
            end: found.head,
            text: format!("{lead}pub(crate) "),
        }],
        vis if is_crate_visible(vis) => vec![Edit {
            start: found.head,
            end: found.head,
            text: lead,
        }],
        vis => {
            let end = lines.offset(text, vis.span().end());
            vec![Edit {
                start: found.head,
                end,
                text: format!("{lead}pub(crate)"),
            }]
        }
    }
}

/// The file that declares the module `file` holds, and the module's
/// name: `render/strokes.rs` is declared in `render.rs` or
/// `render/mod.rs`, `render.rs` in `main.rs` or `lib.rs`.
fn get_parents(file: &str) -> Vec<(String, String)> {
    let path = file.strip_suffix(".rs").unwrap_or(file);
    let (dir, name) = match path.rsplit_once('/') {
        Some((dir, "mod")) => match dir.rsplit_once('/') {
            Some((parent, name)) => (Some(parent.to_string()), name.to_string()),
            None => (None, dir.to_string()),
        },
        Some((dir, name)) => (Some(dir.to_string()), name.to_string()),
        None => (None, path.to_string()),
    };
    if matches!(name.as_str(), "main" | "lib") && dir.is_none() {
        return Vec::new();
    }
    match dir {
        Some(dir) => vec![
            (format!("{dir}.rs"), name.clone()),
            (format!("{dir}/mod.rs"), name),
        ],
        None => vec![
            ("main.rs".to_string(), name.clone()),
            ("lib.rs".to_string(), name),
        ],
    }
}

/// Makes the module declarations that lead to `file` visible to the
/// whole crate, so an experiment can name what the file holds.
fn module_edits(
    file: &str,
    files: &BTreeMap<String, String>,
    edits: &mut BTreeMap<String, Vec<Edit>>,
    seen: &mut BTreeSet<String>,
) {
    if !seen.insert(file.to_string()) {
        return;
    }
    for (parent, name) in get_parents(file) {
        let Some(text) = files.get(&parent) else {
            continue;
        };
        let Ok(ast) = syn::parse_file(text) else {
            continue;
        };
        let lines = Lines::new(text);
        for item in &ast.items {
            if let syn::Item::Mod(module) = item {
                if module.ident == name
                    && module.content.is_none()
                    && !is_crate_visible(&module.vis)
                {
                    let head = match &module.vis {
                        syn::Visibility::Inherited => module.mod_token.span(),
                        vis => vis.span(),
                    };
                    let start = lines.offset(text, head.start());
                    let end = match &module.vis {
                        syn::Visibility::Inherited => start,
                        vis => lines.offset(text, vis.span().end()),
                    };
                    let replacement = if start == end {
                        "pub(crate) "
                    } else {
                        "pub(crate)"
                    };
                    edits.entry(parent.clone()).or_default().push(Edit {
                        start,
                        end,
                        text: replacement.to_string(),
                    });
                }
            }
        }
        module_edits(&parent, files, edits, seen);
    }
}

/// Inline modules on the way to a target are made visible to the crate
/// too.
fn inline_module_edits(text: &str, ast: &syn::File, item: &str, edits: &mut Vec<Edit>) {
    let lines = Lines::new(text);
    let path: Vec<&str> = item.split("::").collect();
    let mut items = &ast.items;
    for name in &path[..path.len().saturating_sub(1)] {
        let module = items.iter().find_map(|item| match item {
            syn::Item::Mod(module) if module.ident == name => Some(module),
            _ => None,
        });
        let Some(module) = module else { return };
        if !is_crate_visible(&module.vis) {
            let start = lines.offset(text, module.mod_token.span().start());
            if matches!(module.vis, syn::Visibility::Inherited) {
                edits.push(Edit {
                    start,
                    end: start,
                    text: "pub(crate) ".to_string(),
                });
            }
        }
        match &module.content {
            Some((_, inner)) => items = inner,
            None => return,
        }
    }
}

struct Literals<'a> {
    text: &'a str,
    lines: Lines,
    names: &'a BTreeSet<String>,
    field: &'a str,
    impls: Vec<Option<String>>,
    edits: Vec<Edit>,
}

impl Literals<'_> {
    fn matches(&self, path: &syn::Path) -> bool {
        let Some(last) = path.segments.last() else {
            return false;
        };
        let name = last.ident.to_string();
        if name == "Self" && path.segments.len() == 1 {
            matches!(self.impls.last(), Some(Some(current)) if self.names.contains(current))
        } else {
            self.names.contains(&name)
        }
    }

    fn insert_after(&mut self, brace: &syn::token::Brace, text: String) {
        let offset = self.lines.offset(self.text, brace.span.open().end());
        self.edits.push(Edit {
            start: offset,
            end: offset,
            text,
        });
    }
}

impl<'ast> Visit<'ast> for Literals<'_> {
    fn visit_item_impl(&mut self, block: &'ast syn::ItemImpl) {
        self.impls.push(type_name(&block.self_ty));
        syn::visit::visit_item_impl(self, block);
        self.impls.pop();
    }

    fn visit_expr_struct(&mut self, literal: &'ast syn::ExprStruct) {
        if literal.dot2_token.is_none() && self.matches(&literal.path) {
            let text = format!(" {}: ::core::default::Default::default(),", self.field);
            self.insert_after(&literal.brace_token, text);
        }
        syn::visit::visit_expr_struct(self, literal);
    }

    fn visit_pat_struct(&mut self, pattern: &'ast syn::PatStruct) {
        if pattern.rest.is_none() && self.matches(&pattern.path) {
            let text = format!(" {}: _,", self.field);
            self.insert_after(&pattern.brace_token, text);
        }
        syn::visit::visit_pat_struct(self, pattern);
    }
}

/// Whether `item` derives the trait `name`.
fn derives(item: &syn::ItemStruct, name: &str) -> bool {
    item.attrs.iter().any(|attr| {
        let mut found = false;
        if attr.path().is_ident("derive") {
            let _ = attr.parse_nested_meta(|meta| {
                if meta.path.segments.last().is_some_and(|s| s.ident == name) {
                    found = true;
                }
                Ok(())
            });
        }
        found
    })
}

fn extension_edit(
    text: &str,
    ast: &syn::File,
    extension: &Extension,
    field: &str,
    field_type: &str,
) -> Result<Edit, String> {
    let found: Vec<&syn::ItemStruct> = ast
        .items
        .iter()
        .filter_map(|item| match item {
            syn::Item::Struct(item) if item.ident == extension.name => Some(item),
            _ => None,
        })
        .collect();
    match found.as_slice() {
        [item] if derives(item, "Copy") => Err(format!(
            "{} in {} derives Copy, so it can't hold experiment data: keep it on the shape",
            extension.name, extension.file
        )),
        [item] => match &item.fields {
            syn::Fields::Named(fields) => {
                let lines = Lines::new(text);
                let offset = lines.offset(text, fields.brace_token.span.open().end());
                Ok(Edit {
                    start: offset,
                    end: offset,
                    text: format!(" #[allow(dead_code)] pub(crate) {field}: {field_type},"),
                })
            }
            _ => Err(format!(
                "{} in {} has no named fields",
                extension.name, extension.file
            )),
        },
        [] => Err(format!(
            "{} has no struct {}",
            extension.file, extension.name
        )),
        many => Err(format!(
            "{} has {} structs named {}",
            extension.file,
            many.len(),
            extension.name
        )),
    }
}

// ---- Shape types

/// The enum named by the last part of `target.item`, at the top of its
/// file.
fn find_enum<'a>(ast: &'a syn::File, target: &Target) -> Result<&'a syn::ItemEnum, String> {
    let found: Vec<&syn::ItemEnum> = ast
        .items
        .iter()
        .filter_map(|item| match item {
            syn::Item::Enum(item) if item.ident == target.item => Some(item),
            _ => None,
        })
        .collect();
    match found.as_slice() {
        [item] => Ok(item),
        _ => Err(format!("{} has no enum {}", target.file, target.item)),
    }
}

/// Adds `variants` before the closing brace of `item`, each built by
/// `format`.
fn variant_edit(
    text: &str,
    item: &syn::ItemEnum,
    variants: impl Iterator<Item = String>,
) -> Vec<Edit> {
    let lines = Lines::new(text);
    let close = lines.offset(text, item.brace_token.span.close().start());
    let added: String = variants
        .map(|variant| format!("    {variant},\n"))
        .collect();
    let mut edits = vec![Edit {
        start: close,
        end: close,
        text: added,
    }];
    if let Some(last) = item.variants.last() {
        if !item.variants.trailing_punct() {
            let end = lines.offset(text, last.span().end());
            edits.push(Edit {
                start: end,
                end,
                text: ",".to_string(),
            });
        }
    }
    edits
}

fn get_last_discriminant(item: &syn::ItemEnum) -> Result<u64, String> {
    item.variants
        .iter()
        .map(|variant| match &variant.discriminant {
            Some((
                _,
                syn::Expr::Lit(syn::ExprLit {
                    lit: syn::Lit::Int(value),
                    ..
                }),
            )) => value.base10_parse::<u64>().map_err(|e| e.to_string()),
            _ => Err(format!("{} has a value that isn't a number", variant.ident)),
        })
        .try_fold(None, |last: Option<u64>, value| {
            value.map(|value| Some(last.map_or(value, |last| last.max(value))))
        })?
        .ok_or_else(|| format!("{} has no values", item.ident))
}

/// True when `path` names a variant of the enum `name`: `Type::Rect`,
/// `crate::shapes::Type::Rect`, or `Self::Rect` inside its `impl`.
fn names_variant(path: &syn::Path, name: &str, inside: bool) -> bool {
    let segments: Vec<String> = path.segments.iter().map(|s| s.ident.to_string()).collect();
    match segments.as_slice() {
        [.., enum_name, _] if enum_name == name => true,
        [first, _] if first == "Self" => inside,
        _ => false,
    }
}

fn pat_names_variant(pat: &syn::Pat, name: &str, inside: bool) -> bool {
    match pat {
        syn::Pat::Path(p) => names_variant(&p.path, name, inside),
        syn::Pat::TupleStruct(p) => {
            names_variant(&p.path, name, inside)
                || p.elems.iter().any(|e| pat_names_variant(e, name, inside))
        }
        syn::Pat::Struct(p) => names_variant(&p.path, name, inside),
        syn::Pat::Or(p) => p.cases.iter().any(|c| pat_names_variant(c, name, inside)),
        syn::Pat::Tuple(p) => p.elems.iter().any(|e| pat_names_variant(e, name, inside)),
        syn::Pat::Reference(p) => pat_names_variant(&p.pat, name, inside),
        syn::Pat::Paren(p) => pat_names_variant(&p.pat, name, inside),
        syn::Pat::Ident(p) => p
            .subpat
            .as_ref()
            .is_some_and(|(_, sub)| pat_names_variant(sub, name, inside)),
        _ => false,
    }
}

/// True when the arm takes every value: `_` or a plain binding, with no
/// guard.
fn is_catch_all(arm: &syn::Arm) -> bool {
    arm.guard.is_none()
        && match &arm.pat {
            syn::Pat::Wild(_) => true,
            syn::Pat::Ident(p) => p.subpat.is_none(),
            _ => false,
        }
}

/// True when the arm's body builds a variant of the enum `name`.
fn builds_variant(arm: &syn::Arm, name: &str) -> bool {
    match &*arm.body {
        syn::Expr::Path(e) => names_variant(&e.path, name, false),
        syn::Expr::Call(e) => {
            matches!(&*e.func, syn::Expr::Path(f) if names_variant(&f.path, name, false))
        }
        _ => false,
    }
}

/// Finds the `match` expressions that list every variant of the shape
/// type enum, or of the raw enum, and adds what the new variants need:
/// a conversion arm per variant where every arm turns a raw value into
/// a shape type, and otherwise an arm that panics.
struct Matches<'a> {
    text: &'a str,
    lines: Lines,
    type_name: &'a str,
    raw_name: &'a str,
    variants: &'a [Variant],
    impls: Vec<Option<String>>,
    edits: Vec<Edit>,
}

impl Matches<'_> {
    fn insert_before_close(&mut self, expr: &syn::ExprMatch, arms: String) {
        let offset = self
            .lines
            .offset(self.text, expr.brace_token.span.close().start());
        let comma = match expr.arms.last() {
            Some(last) if last.comma.is_none() => ",",
            _ => "",
        };
        self.edits.push(Edit {
            start: offset,
            end: offset,
            text: format!("{comma}\n{arms}"),
        });
    }
}

impl<'ast> Visit<'ast> for Matches<'_> {
    fn visit_item_impl(&mut self, block: &'ast syn::ItemImpl) {
        self.impls.push(type_name(&block.self_ty));
        syn::visit::visit_item_impl(self, block);
        self.impls.pop();
    }

    fn visit_expr_match(&mut self, expr: &'ast syn::ExprMatch) {
        let inside =
            |name: &str| matches!(self.impls.last(), Some(Some(current)) if current == name);
        let names = |name: &str| {
            let inside = inside(name);
            expr.arms
                .iter()
                .any(|arm| pat_names_variant(&arm.pat, name, inside))
        };
        if !expr.arms.iter().any(is_catch_all) {
            if names(self.raw_name)
                && expr
                    .arms
                    .iter()
                    .all(|arm| builds_variant(arm, self.type_name))
            {
                let arms: String = self
                    .variants
                    .iter()
                    .map(|v| {
                        format!(
                            "{raw}::{name} => {ty}::{name}(::core::default::Default::default()),\n",
                            raw = self.raw_name,
                            ty = self.type_name,
                            name = v.name
                        )
                    })
                    .collect();
                self.insert_before_close(expr, arms);
            } else if names(self.type_name) || names(self.raw_name) {
                self.insert_before_close(
                    expr,
                    "#[allow(unreachable_patterns)]\n_ => panic!(\"kitchen: shape type not handled\"),\n"
                        .to_string(),
                );
            }
        }
        syn::visit::visit_expr_match(self, expr);
    }
}

/// The edits that add the shape types of `input`: the variants, their
/// raw values, and the arms of every `match` that lists all of them.
fn variant_edits(
    input: &WeaveInput,
    asts: &BTreeMap<String, syn::File>,
    edits: &mut BTreeMap<String, Vec<Edit>>,
    values: &mut BTreeMap<String, u64>,
    problems: &mut Vec<String>,
) {
    let (Some(type_enum), Some(raw_enum)) = (&input.type_enum, &input.raw_enum) else {
        problems.push("shape types need the shape type enum and the raw enum".to_string());
        return;
    };
    for (target, raw) in [(type_enum, false), (raw_enum, true)] {
        let (Some(text), Some(ast)) = (input.files.get(&target.file), asts.get(&target.file))
        else {
            problems.push(format!("{} doesn't exist", target.file));
            continue;
        };
        let item = match find_enum(ast, target) {
            Ok(item) => item,
            Err(problem) => {
                problems.push(problem);
                continue;
            }
        };
        let added: Vec<String> = if raw {
            match get_last_discriminant(item) {
                Ok(last) => input
                    .variants
                    .iter()
                    .zip(last + 1..)
                    .map(|(variant, value)| {
                        values.insert(variant.name.clone(), value);
                        format!("{} = {value}", variant.name)
                    })
                    .collect(),
                Err(problem) => {
                    problems.push(format!("{}: {problem}", target.file));
                    continue;
                }
            }
        } else {
            input
                .variants
                .iter()
                .map(|variant| format!("{}({})", variant.name, variant.data))
                .collect()
        };
        edits
            .entry(target.file.clone())
            .or_default()
            .extend(variant_edit(text, item, added.into_iter()));
    }
    for (file, ast) in asts {
        let text = &input.files[file];
        let mut matches = Matches {
            text,
            lines: Lines::new(text),
            type_name: &type_enum.item,
            raw_name: &raw_enum.item,
            variants: &input.variants,
            impls: Vec::new(),
            edits: Vec::new(),
        };
        matches.visit_file(ast);
        if !matches.edits.is_empty() {
            edits.entry(file.clone()).or_default().extend(matches.edits);
        }
    }
}

// ---- Opening items to the crate

/// The edit that makes an item with `vis`, whose first token after its
/// attributes starts at `head`, visible to the crate; none when it is.
fn open_edit(
    text: &str,
    lines: &Lines,
    vis: &syn::Visibility,
    head: proc_macro2::Span,
) -> Option<Edit> {
    match vis {
        syn::Visibility::Inherited => {
            let start = lines.offset(text, head.start());
            Some(Edit {
                start,
                end: start,
                text: "pub(crate) ".to_string(),
            })
        }
        vis if is_crate_visible(vis) => None,
        vis => Some(Edit {
            start: lines.offset(text, vis.span().start()),
            end: lines.offset(text, vis.span().end()),
            text: "pub(crate)".to_string(),
        }),
    }
}

/// The visibility of an item an open can name, and the span of its
/// first token after its attributes.
fn item_head(item: &syn::Item) -> Option<(&syn::Ident, &syn::Visibility, proc_macro2::Span)> {
    use syn::Item;
    match item {
        Item::Fn(f) => Some((&f.sig.ident, &f.vis, head_span(&f.vis, &f.sig))),
        Item::Struct(s) => Some((&s.ident, &s.vis, s.struct_token.span)),
        Item::Enum(e) => Some((&e.ident, &e.vis, e.enum_token.span)),
        Item::Mod(m) => Some((&m.ident, &m.vis, m.mod_token.span)),
        Item::Const(c) => Some((&c.ident, &c.vis, c.const_token.span)),
        Item::Static(s) => Some((&s.ident, &s.vis, s.static_token.span)),
        Item::Type(t) => Some((&t.ident, &t.vis, t.type_token.span)),
        _ => None,
    }
}

fn open_in(
    text: &str,
    lines: &Lines,
    items: &[syn::Item],
    path: &[&str],
    edits: &mut Vec<Edit>,
) -> usize {
    let mut count = 0;
    match path {
        [name] => {
            for item in items {
                let Some((ident, vis, head)) = item_head(item) else {
                    continue;
                };
                if ident != name {
                    continue;
                }
                count += 1;
                let head = match vis {
                    syn::Visibility::Inherited => head,
                    _ => vis.span(),
                };
                edits.extend(open_edit(text, lines, vis, head));
                if let syn::Item::Struct(item) = item {
                    for field in &item.fields {
                        let head = field.ident.as_ref().map_or(field.ty.span(), |i| i.span());
                        edits.extend(open_edit(text, lines, &field.vis, head));
                    }
                }
            }
        }
        [first, rest @ ..] => {
            for item in items {
                match item {
                    syn::Item::Mod(module) if module.ident == first => {
                        if let Some((_, items)) = &module.content {
                            count += open_in(text, lines, items, rest, edits);
                        }
                    }
                    syn::Item::Impl(block)
                        if rest.len() == 1
                            && block.trait_.is_none()
                            && type_name(&block.self_ty).as_deref() == Some(first) =>
                    {
                        for member in &block.items {
                            if let syn::ImplItem::Fn(method) = member {
                                if method.sig.ident == rest[0] {
                                    count += 1;
                                    let head = head_span(&method.vis, &method.sig);
                                    edits.extend(open_edit(text, lines, &method.vis, head));
                                }
                            }
                        }
                    }
                    _ => {}
                }
            }
        }
        [] => {}
    }
    count
}

/// The edits that open `open` to the crate.
fn open_edits(text: &str, ast: &syn::File, open: &Target) -> Result<Vec<Edit>, String> {
    let path: Vec<&str> = open.item.split("::").collect();
    let mut edits = Vec::new();
    match open_in(text, &Lines::new(text), &ast.items, &path, &mut edits) {
        0 => Err(format!("{} has no {} to open", open.file, open.item)),
        1 => Ok(edits),
        many => Err(format!(
            "{} has {} items named {}",
            open.file, many, open.item
        )),
    }
}

/// Weaves the overrides and extensions into `input.files`. Returns the
/// files that changed. Any problem leaves every file as it was.
pub fn weave(input: &WeaveInput) -> WeaveOutput {
    let mut problems = Vec::new();
    let (files, overrides) = move_trait_methods(input, &mut problems);
    let moved = WeaveInput {
        files,
        overrides,
        ..input.clone()
    };
    let input = &moved;
    let mut edits: BTreeMap<String, Vec<Edit>> = BTreeMap::new();
    let mut asts = BTreeMap::new();
    for (file, text) in &input.files {
        match parse(file, text) {
            Ok(ast) => {
                asts.insert(file.clone(), ast);
            }
            Err(problem) => problems.push(problem),
        }
    }

    let mut seen = BTreeSet::new();
    let mut targets = BTreeSet::new();
    for item in &input.overrides {
        let target = &item.target;
        if !targets.insert(target.clone()) {
            problems.push(format!("{}::{} is listed twice", target.file, target.item));
            continue;
        }
        let (Some(text), Some(ast)) = (input.files.get(&target.file), asts.get(&target.file))
        else {
            if input.files.contains_key(&target.file) {
                continue;
            }
            problems.push(format!("{} doesn't exist", target.file));
            continue;
        };
        if item.versions.is_empty() {
            problems.push(format!("{}::{} has no versions", target.file, target.item));
            continue;
        }
        match find(target, text, ast) {
            Ok(found) => {
                let attribute = format_attribute(target, &item.versions, found.associated);
                let file_edits = edits.entry(target.file.clone()).or_default();
                file_edits.extend(override_edits(text, &found, attribute));
                inline_module_edits(text, ast, &target.item, file_edits);
                module_edits(&target.file, &input.files, &mut edits, &mut seen);
            }
            Err(problem) => problems.push(problem),
        }
    }

    for open in &input.opens {
        // An override already opens its target.
        if targets.contains(open) {
            continue;
        }
        match (input.files.get(&open.file), asts.get(&open.file)) {
            (Some(text), Some(ast)) => match open_edits(text, ast, open) {
                Ok(open_edits) => edits
                    .entry(open.file.clone())
                    .or_default()
                    .extend(open_edits),
                Err(problem) => problems.push(problem),
            },
            (None, _) => problems.push(format!("{} doesn't exist", open.file)),
            _ => {}
        }
    }

    if !input.extensions.is_empty() {
        let names: BTreeSet<String> = input.extensions.iter().map(|e| e.name.clone()).collect();
        for extension in &input.extensions {
            match (input.files.get(&extension.file), asts.get(&extension.file)) {
                (Some(text), Some(ast)) => {
                    match extension_edit(text, ast, extension, &input.field, &input.field_type) {
                        Ok(edit) => edits.entry(extension.file.clone()).or_default().push(edit),
                        Err(problem) => problems.push(problem),
                    }
                }
                (None, _) => problems.push(format!("{} doesn't exist", extension.file)),
                _ => {}
            }
        }
        for (file, ast) in &asts {
            let text = &input.files[file];
            let mut literals = Literals {
                text,
                lines: Lines::new(text),
                names: &names,
                field: &input.field,
                impls: Vec::new(),
                edits: Vec::new(),
            };
            literals.visit_file(ast);
            if !literals.edits.is_empty() {
                edits
                    .entry(file.clone())
                    .or_default()
                    .extend(literals.edits);
            }
        }
    }

    let mut values = BTreeMap::new();
    if !input.variants.is_empty() {
        variant_edits(input, &asts, &mut edits, &mut values, &mut problems);
    }

    if !problems.is_empty() {
        return WeaveOutput {
            files: BTreeMap::new(),
            problems,
            values: BTreeMap::new(),
        };
    }
    let files = edits
        .into_iter()
        .map(|(file, file_edits)| {
            let text = apply(&input.files[&file], file_edits);
            (file, text)
        })
        .collect();
    WeaveOutput {
        files,
        problems: Vec::new(),
        values,
    }
}

#[cfg(test)]
mod tests;

// ---- Replacements

/// What `replacement` reads: the version of `file` that holds the item
/// to copy, the item's path in it and the name the copy takes.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ReplacementInput {
    pub file: String,
    pub text: String,
    pub item: String,
    pub name: String,
}

/// Returns `item` of `text` written as the version an override takes
/// (see `macros::overridable`): a free function named `name`, with the
/// receiver of a method first as `this`, then the arguments, then
/// `_next`, a function pointer of the item's own signature, and
/// `_variant`. Its body is the item's, with `self` as `this` and `Self`
/// as the receiver's type. It doesn't call `_next`: it takes the place
/// of core's version, as a port of a branch that changed core does.
///
/// A trait method, a generic function and a method whose result borrows
/// from its receiver with an elided lifetime are refused: no function
/// pointer can stand for the first two, and the third needs its
/// lifetimes named by hand.
pub fn replacement(input: &ReplacementInput) -> Result<String, String> {
    let ReplacementInput {
        file,
        text,
        item,
        name,
    } = input;
    let ast = parse(file, text)?;
    let path: Vec<&str> = item.split("::").collect();
    let mut found = Vec::new();
    find_in(&ast.items, &path, &mut found);
    let (sig, block, is_method) = match found.as_slice() {
        [] => return Err(format!("{file} has no {item}")),
        [FoundItem::Fn(function)] => (&function.sig, &*function.block, false),
        [FoundItem::Method(method)] => (&method.sig, &method.block, true),
        [FoundItem::TraitMethod(..)] => {
            return Err(format!("{item} in {file} is a trait method"));
        }
        many => return Err(format!("{file} has {} items named {item}", many.len())),
    };
    if sig.generics.type_params().next().is_some() || sig.generics.const_params().next().is_some() {
        return Err(format!(
            "{item} in {file} is generic, so no function pointer can be its next"
        ));
    }
    let lines = Lines::new(text);
    let slice = |span: proc_macro2::Span| {
        &text[lines.offset(text, span.start())..lines.offset(text, span.end())]
    };
    let self_type = if is_method {
        Some(path[path.len() - 2])
    } else {
        None
    };
    // A free function can't say `Self`: it names the type.
    let named = |ty: &str| match self_type {
        Some(self_type) => replace_word(ty, "Self", self_type, false),
        None => ty.to_string(),
    };
    let mut params = Vec::new();
    let mut types = Vec::new();
    let mut borrowing = false;
    for input in &sig.inputs {
        match input {
            syn::FnArg::Receiver(receiver) => {
                let Some(self_type) = self_type else {
                    return Err(format!("{item} in {file} has a receiver outside an impl"));
                };
                let ty = match &receiver.reference {
                    Some((_, lifetime)) => {
                        borrowing = true;
                        let lifetime = lifetime
                            .as_ref()
                            .map(|l| format!("{l} "))
                            .unwrap_or_default();
                        let mutability = if receiver.mutability.is_some() {
                            "mut "
                        } else {
                            ""
                        };
                        format!("&{lifetime}{mutability}{self_type}")
                    }
                    None => self_type.to_string(),
                };
                let binding = if receiver.reference.is_none() && receiver.mutability.is_some() {
                    "mut this"
                } else {
                    "this"
                };
                params.push(format!("{binding}: {ty}"));
                types.push(ty);
            }
            syn::FnArg::Typed(typed) => {
                let ty = named(slice(typed.ty.span()));
                params.push(format!("{}: {ty}", slice(typed.pat.span())));
                types.push(ty);
            }
        }
    }
    let output = match &sig.output {
        syn::ReturnType::Default => String::new(),
        syn::ReturnType::Type(_, ty) => {
            let ty = slice(ty.span());
            if borrowing
                && (ty.contains('&') || ty.contains("'_"))
                && sig.generics.lifetimes().next().is_none()
            {
                return Err(format!(
                    "{item} in {file} returns a borrow of its receiver: name its lifetimes by hand"
                ));
            }
            format!(" -> {}", named(ty))
        }
    };
    let lifetimes: Vec<String> = sig
        .generics
        .lifetimes()
        .map(|l| l.lifetime.to_string())
        .collect();
    let (generics, for_lifetimes) = if lifetimes.is_empty() {
        (String::new(), String::new())
    } else {
        let list = lifetimes.join(", ");
        (format!("<{list}>"), format!("for<{list}> "))
    };
    let next = format!("{for_lifetimes}fn({}){output}", types.join(", "));
    let mut body = replace_word(slice(block.span()), "self", "this", true);
    if let Some(self_type) = self_type {
        body = replace_word(&body, "Self", self_type, false);
    }
    params.push(format!("_next: {next}"));
    params.push("_variant: u8".to_string());
    Ok(format!(
        "#[allow(clippy::too_many_arguments)]\npub(crate) fn {name}{generics}({}){output} {body}",
        params.join(", ")
    ))
}

/// Replaces `word` in `text` where it stands alone, and, with
/// `skip_paths`, not where it starts a path (`self::module`).
fn replace_word(text: &str, word: &str, with: &str, skip_paths: bool) -> String {
    let is_ident = |c: char| c.is_alphanumeric() || c == '_';
    let mut result = String::with_capacity(text.len());
    let mut rest = text;
    while let Some(at) = rest.find(word) {
        let before = rest[..at].chars().next_back();
        let after = &rest[at + word.len()..];
        let alone = !before.is_some_and(is_ident) && !after.chars().next().is_some_and(is_ident);
        let path = skip_paths && after.starts_with("::");
        result.push_str(&rest[..at]);
        result.push_str(if alone && !path { with } else { word });
        rest = after;
    }
    result.push_str(rest);
    result
}
