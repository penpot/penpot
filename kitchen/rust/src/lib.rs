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
//! stays as written.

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
    vis: syn::Visibility,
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
                            && block.trait_.is_none()
                            && type_name(&block.self_ty).as_deref() == Some(first) =>
                    {
                        for member in &block.items {
                            if let syn::ImplItem::Fn(method) = member {
                                if method.sig.ident == rest[0] {
                                    found.push(FoundItem::Method(method));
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
            let (span, head_span, vis) = match item {
                FoundItem::Fn(function) => (
                    function.span(),
                    head_span(&function.vis, &function.sig),
                    function.vis.clone(),
                ),
                FoundItem::Method(method) => (
                    method.span(),
                    head_span(&method.vis, &method.sig),
                    method.vis.clone(),
                ),
            };
            let (start, end) = range(span);
            Ok(Found {
                start,
                end,
                head: lines.offset(text, head_span.start()),
                vis,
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

fn format_attribute(target: &Target, versions: &[Version]) -> String {
    let versions = versions
        .iter()
        .map(|version| format!("{} => {}", version.index, version.path))
        .collect::<Vec<_>>()
        .join(", ");
    format!(
        "#[macros::overridable(target = \"{}::{}\", versions({}))]",
        target.file, target.item, versions
    )
}

fn override_edits(text: &str, found: &Found, attribute: String) -> Vec<Edit> {
    let lines = Lines::new(text);
    let indent = lines.indent(text, found.head);
    let lead = format!("{attribute}\n{indent}");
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
                let attribute = format_attribute(target, &item.versions);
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

    if !problems.is_empty() {
        return WeaveOutput {
            files: BTreeMap::new(),
            problems,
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
    }
}

#[cfg(test)]
mod tests;
