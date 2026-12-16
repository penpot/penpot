// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at http://mozilla.org/MPL/2.0/.
//
// Copyright (c) KALEIDOS SUBSIDIARY SL

//! `kitchen-rust hash` reads `{"files": {..}, "targets": [..]}` on stdin
//! and writes the hash of each target, or why it has none.
//! `kitchen-rust weave` reads a `WeaveInput` and writes a `WeaveOutput`.
//! `kitchen-rust items` reads `{"files": {..}}` and writes, for each
//! file, `{"Ok": [..]}` with its items or `{"Err": ".."}`.
//! `kitchen-rust replacement` reads a `ReplacementInput` and writes
//! `{"Ok": ".."}` with the version an override takes, or `{"Err": ".."}`.

use std::collections::BTreeMap;
use std::io::Read;
use std::process::ExitCode;

use kitchen_rust::{hash, items, replacement, weave, ReplacementInput, Target, WeaveInput};
use serde::Deserialize;

#[derive(Deserialize)]
struct ItemsInput {
    files: BTreeMap<String, String>,
}

#[derive(Deserialize)]
struct HashInput {
    files: BTreeMap<String, String>,
    targets: Vec<Target>,
}

fn run(command: &str, input: &str) -> Result<String, String> {
    let to_json = |value: serde_json::Result<String>| value.map_err(|e| e.to_string());
    match command {
        "hash" => {
            let input: HashInput = serde_json::from_str(input).map_err(|e| e.to_string())?;
            to_json(serde_json::to_string(&hash(&input.files, &input.targets)))
        }
        "items" => {
            let input: ItemsInput = serde_json::from_str(input).map_err(|e| e.to_string())?;
            to_json(serde_json::to_string(&items(&input.files)))
        }
        "weave" => {
            let input: WeaveInput = serde_json::from_str(input).map_err(|e| e.to_string())?;
            to_json(serde_json::to_string(&weave(&input)))
        }
        "replacement" => {
            let input: ReplacementInput = serde_json::from_str(input).map_err(|e| e.to_string())?;
            to_json(serde_json::to_string(&replacement(&input)))
        }
        other => Err(format!(
            "unknown command {other:?}: use hash, items, replacement or weave"
        )),
    }
}

fn main() -> ExitCode {
    let command = std::env::args().nth(1).unwrap_or_default();
    let mut input = String::new();
    if let Err(error) = std::io::stdin().read_to_string(&mut input) {
        eprintln!("kitchen-rust: {error}");
        return ExitCode::FAILURE;
    }
    match run(&command, &input) {
        Ok(output) => {
            println!("{output}");
            ExitCode::SUCCESS
        }
        Err(error) => {
            eprintln!("kitchen-rust: {error}");
            ExitCode::FAILURE
        }
    }
}
