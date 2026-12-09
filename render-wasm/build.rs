use std::{env, path::PathBuf};

fn main() {
    if env::var("TARGET").as_deref() != Ok("wasm32-unknown-emscripten") {
        return;
    }

    let source = PathBuf::from(env::var_os("CARGO_MANIFEST_DIR").unwrap())
        .join("src/wasm/allocator_stats.c");
    println!("cargo:rerun-if-changed={}", source.display());
    println!("cargo:rustc-link-arg={}", source.display());
}
