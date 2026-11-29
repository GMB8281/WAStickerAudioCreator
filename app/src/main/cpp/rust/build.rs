use std::path::{Path, PathBuf};

/// Only real stand-alone tools/demos are excluded — by FILE NAME.
/// Never sniff file contents for "main()": several library sources carry a
/// test harness behind an #ifdef (celt/laplace.c, src/extensions.c) and
/// dropping them breaks the link with undefined ec_laplace_* /
/// opus_packet_extensions_* symbols.
fn is_tool(name: &str) -> bool {
    name.ends_with("_demo.c")
        || matches!(
            name,
            "opus_compare.c" | "dump_modes.c" | "opus_demo.c" | "repacketizer_demo.c"
        )
}

fn add_c_dir(b: &mut cc::Build, dir: &Path, added: &mut Vec<String>) {
    let rd = match std::fs::read_dir(dir) {
        Ok(rd) => rd,
        Err(e) => panic!("cannot read {}: {e}", dir.display()),
    };
    for entry in rd.flatten() {
        let p = entry.path();
        if !p.extension().map(|e| e == "c").unwrap_or(false) {
            continue;
        }
        let name = p.file_name().and_then(|s| s.to_str()).unwrap_or("").to_string();
        if is_tool(&name) {
            continue;
        }
        added.push(name);
        b.file(p);
    }
}

fn main() {
    // ------------------------------------------------------------------
    // libwebp + the two C shims
    // ------------------------------------------------------------------
    let root = PathBuf::from("vendor/libwebp");
    if !root.join("src/webp/encode.h").exists() {
        panic!("vendor/libwebp is missing. Run ./build-rust.sh (it fetches libwebp automatically).");
    }
    let mut b = cc::Build::new();
    b.include(&root).include(root.join("src"));
    b.warnings(false);
    b.flag_if_supported("-fno-strict-aliasing");
    let mut webp_added: Vec<String> = Vec::new();
    // Arch-specific files inside these dirs are guarded by their own WEBP_HAVE_*
    // macros, so compiling all of them is safe for both arm64 and x86_64.
    for dir in [
        "src/dec", "src/enc", "src/dsp", "src/utils", "src/mux", "src/demux", "sharpyuv",
    ] {
        add_c_dir(&mut b, &root.join(dir), &mut webp_added);
    }
    b.file("shim/anim_shim.c");
    b.file("shim/frames_shim.c");
    b.compile("webp_anim");

    // ------------------------------------------------------------------
    // libopus — float build, scalar C (arch dirs are skipped; the intrinsics
    // paths are only enabled via OPUS_* macros we do not set).
    // ------------------------------------------------------------------
    let opus = PathBuf::from("vendor/libopus");
    if !opus.join("include/opus.h").exists() {
        panic!("vendor/libopus is missing. Run ./build-rust.sh (it fetches libopus automatically).");
    }
    let mut o = cc::Build::new();
    o.include(&opus)
        .include(opus.join("include"))
        .include(opus.join("celt"))
        .include(opus.join("silk"))
        .include(opus.join("silk/float"));
    o.define("OPUS_BUILD", None)
        .define("USE_ALLOCA", None)
        .define("HAVE_LRINTF", None);
    o.warnings(false);
    o.flag_if_supported("-fno-strict-aliasing");
    let mut opus_added: Vec<String> = Vec::new();
    for dir in ["celt", "silk", "silk/float", "src"] {
        add_c_dir(&mut o, &opus.join(dir), &mut opus_added);
    }

    // Fail loudly (instead of at link time) if a required source was skipped.
    for required in ["celt/laplace.c", "src/extensions.c", "src/repacketizer.c"] {
        let p = opus.join(required);
        if p.exists() {
            let name = p.file_name().and_then(|s| s.to_str()).unwrap_or("");
            if !opus_added.iter().any(|n| n == name) {
                panic!("libopus: {required} exists but was not compiled (check is_tool filter)");
            }
        }
    }
    o.compile("opus");

    println!("cargo:rerun-if-changed=shim/anim_shim.c");
    println!("cargo:rerun-if-changed=shim/frames_shim.c");
    println!("cargo:rerun-if-changed=build.rs");
    println!("cargo:rerun-if-changed=vendor/libwebp");
    println!("cargo:rerun-if-changed=vendor/libopus");
}