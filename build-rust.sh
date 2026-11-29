#!/usr/bin/env bash
# Builds libwa_core.a (with vendored libwebp + libopus) for all app ABIs.
# Can be run from the project root OR from the rust crate directory.
set -euo pipefail

WEBP_VERSION="1.4.0"
OPUS_VERSION="1.5.2"
API=24

# ---------------------------------------------------------------- locate crate
SELF_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

find_crate() {
    local d hit
    for d in "$SELF_DIR" "$PWD" "$PWD/app/src/main/cpp/rust" "$SELF_DIR/app/src/main/cpp/rust"; do
        if [ -f "$d/Cargo.toml" ] && grep -q 'name *= *"wa_core"' "$d/Cargo.toml"; then
            (cd "$d" && pwd)
            return 0
        fi
    done
    hit="$(find "$PWD" -maxdepth 7 -type f -path '*/cpp/rust/Cargo.toml' 2>/dev/null | head -1)"
    if [ -n "$hit" ]; then
        dirname "$hit"
        return 0
    fi
    return 1
}

CRATE="$(find_crate)" || {
    echo "ERROR: cannot find the wa_core crate (Cargo.toml)." >&2
    exit 1
}
cd "$CRATE"
echo ">> crate dir: $CRATE"

for tool in curl tar rustup cargo; do
    command -v "$tool" >/dev/null 2>&1 || {
        echo "ERROR: '$tool' not found in PATH." >&2
        exit 1
    }
done

mkdir -p vendor

# ---------------------------------------------------------------- fetch helpers
try_download() {
    local url="$1" out="$2"
    echo "   trying: $url"
    if curl -fL --retry 3 --retry-delay 2 --connect-timeout 20 "$url" -o "$out"; then
        if tar -tzf "$out" >/dev/null 2>&1; then
            return 0
        fi
        echo "   downloaded file is not a .tar.gz (ignored)"
    fi
    rm -f "$out"
    return 1
}

# Extracts and moves whichever directory contains $sentinel to $dest.
install_tarball() {
    local tarball="$1" sentinel="$2" dest="$3"
    local tmp="vendor/.extract"
    rm -rf "$tmp"
    mkdir -p "$tmp"
    tar -xzf "$tarball" -C "$tmp"
    local hit root
    hit="$(find "$tmp" -path "*/$sentinel" | head -1)"
    if [ -z "$hit" ]; then
        rm -rf "$tmp"
        return 1
    fi
    root="${hit%/$sentinel}"
    if [ ! -d "$root" ]; then
        rm -rf "$tmp"
        return 1
    fi
    rm -rf "$dest"
    mv "$root" "$dest"
    rm -rf "$tmp" "$tarball"
    return 0
}

fetch_vendor() {
    local name="$1" dest="$2" sentinel="$3"
    shift 3
    if [ -f "$dest/$sentinel" ]; then
        echo ">> $name already present: $dest"
        return 0
    fi
    echo ">> Fetching $name"
    local url
    for url in "$@"; do
        if try_download "$url" "vendor/_dl.tar.gz"; then
            if install_tarball "vendor/_dl.tar.gz" "$sentinel" "$dest"; then
                echo ">> $name OK -> $dest"
                return 0
            fi
            echo "   unexpected archive layout, trying next mirror"
        fi
    done
    rm -f vendor/_dl.tar.gz
    echo "ERROR: could not fetch $name from any mirror." >&2
    return 1
}

fetch_vendor libwebp vendor/libwebp "src/webp/encode.h" \
    "https://storage.googleapis.com/downloads.webmproject.org/releases/webp/libwebp-${WEBP_VERSION}.tar.gz" \
    "https://github.com/webm-project/libwebp/archive/refs/tags/v${WEBP_VERSION}.tar.gz" \
    "https://github.com/webm-project/libwebp/archive/refs/tags/${WEBP_VERSION}.tar.gz" \
    "https://chromium.googlesource.com/webm/libwebp/+archive/refs/tags/v${WEBP_VERSION}.tar.gz"

fetch_vendor libopus vendor/libopus "include/opus.h" \
    "https://downloads.xiph.org/releases/opus/opus-${OPUS_VERSION}.tar.gz" \
    "https://github.com/xiph/opus/archive/refs/tags/v${OPUS_VERSION}.tar.gz" \
    "https://github.com/xiph/opus/archive/refs/tags/${OPUS_VERSION}.tar.gz"

# ---------------------------------------------------------------- NDK
NDK="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-${ANDROID_NDK:-}}}"
if [ -z "$NDK" ]; then
    SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}"
    NDK="$(ls -d "$SDK"/ndk/* 2>/dev/null | sort -V | tail -1 || true)"
fi
if [ -z "$NDK" ] || [ ! -d "$NDK" ]; then
    echo "ERROR: Android NDK not found. Set ANDROID_NDK_HOME." >&2
    exit 1
fi
case "$(uname -s)" in
    Linux*)  HOST=linux-x86_64 ;;
    Darwin*) HOST=darwin-x86_64 ;;
    *) echo "Unsupported host OS" >&2; exit 1 ;;
esac
TOOLCHAIN="$NDK/toolchains/llvm/prebuilt/$HOST/bin"
[ -d "$TOOLCHAIN" ] || { echo "Missing toolchain dir: $TOOLCHAIN" >&2; exit 1; }
echo ">> NDK: $NDK"

# $1 = Rust target triple, $2 = Android ABI (prebuilt dir), $3 = NDK clang prefix
build_target() {
    local TRIPLE="$1" ABI="$2" PREFIX="$3"
    local CC_BIN="$TOOLCHAIN/${PREFIX}${API}-clang"
    if [ ! -x "$CC_BIN" ]; then
        echo "ERROR: missing toolchain $CC_BIN" >&2
        echo "       This NDK does not ship '$ABI'. Remove it from abiFilters in app/build.gradle.kts." >&2
        exit 1
    fi
    rustup target add "$TRIPLE"
    local UP UNDER
    UP="$(echo "$TRIPLE" | tr '[:lower:]-' '[:upper:]_')"
    UNDER="$(echo "$TRIPLE" | tr '-' '_')"
    export "CC_${UNDER}=$CC_BIN"
    export "AR_${UNDER}=$TOOLCHAIN/llvm-ar"
    export "CARGO_TARGET_${UP}_LINKER=$CC_BIN"
    echo ">> cargo build --release --target $TRIPLE"
    cargo build --release --target "$TRIPLE"
    mkdir -p "prebuilt/$ABI"
    cp "target/$TRIPLE/release/libwa_core.a" "prebuilt/$ABI/libwa_core.a"
    echo ">> prebuilt/$ABI/libwa_core.a OK"
}

build_target aarch64-linux-android   arm64-v8a   aarch64-linux-android
build_target armv7-linux-androideabi armeabi-v7a armv7a-linux-androideabi
build_target x86_64-linux-android    x86_64      x86_64-linux-android
build_target i686-linux-android      x86         i686-linux-android

echo ">> All done (arm64-v8a, armeabi-v7a, x86_64, x86). Now build with Gradle."