#!/usr/bin/env bash
# Builds VK_LAYER_DROIDDECK_mali_compat for VoxDeck's arm64-v8a bionic guest.
# The source is DroidDeck's tools/venus/layer at the commit pinned in pins.env, with VoxDeck's
# layer-bionic.patch (getprogname() on bionic) applied by fetch-droiddeck.sh. Builds with NDK
# clang and 16 KB page alignment because VoxDeck's modern container loads bionic libraries.
#
# usage: ANDROID_NDK_HOME=... tools/venus/build-layer.sh headers <deps-dir> | build <deps-dir> <out-dir>
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
# shellcheck source=pins.env
source "$HERE/pins.env"
SDK=vulkan-sdk-1.4.357.0
BCDEC=https://raw.githubusercontent.com/iOrange/bcdec/80859ed3b7afb1c527a2a99d70c61457bea72d0c/bcdec.h
VULKAN_SHA256=e9492f4195282288eaf7b52b9470fbe96f473f294b7a47de6685e405cf89ca2a
SPIRV_SHA256=f606f5682fa2752134f111e1d408929977838ec2d27f2541affc52830572e7f6
BCDEC_SHA256=ce837dd014c91872be327c1577c1ea3cb22a6a1d7c3168ce449ac45045847192
LIBRARY=usr/local/lib/droiddeck-mali/libVkLayer_droiddeck_mali_compat.so
MANIFEST=usr/local/share/vulkan/implicit_layer.d/VkLayer_droiddeck_mali_compat.json

if [ -n "${ANDROID_NDK_HOME:-}" ]; then
    TC="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin"
    CC=${CC:-"$TC/aarch64-linux-android29-clang"}
    STRIP=${STRIP:-"$TC/llvm-strip"}
else
    CC=${CC:-aarch64-linux-android29-clang}
    STRIP=${STRIP:-llvm-strip}
fi

usage() {
    echo "usage: $0 headers <deps-dir> | build <deps-dir> <out-dir>" >&2
    exit 2
}

header_identity() {
    printf '%s\n%s\n' "$SDK" "$BCDEC"
}

headers_match() {
    [ -f "$1/.headers-version" ] && [ "$(cat "$1/.headers-version")" = "$(header_identity)" ]
}

verify_headers() {
    python3 - "$1" "$VULKAN_SHA256" "$SPIRV_SHA256" "$BCDEC_SHA256" <<'PY'
import hashlib
from pathlib import Path
import sys

for name, expected in zip(("vulkan/include", "spirv/include", "bcdec"), sys.argv[2:]):
    root = Path(sys.argv[1]) / name
    digest = hashlib.sha256()
    for path in sorted(root.rglob("*")):
        if path.is_symlink():
            sys.exit(f"Unexpected symlink in Mali headers: {path}")
        if path.is_file():
            digest.update(path.relative_to(root).as_posix().encode() + b"\0")
            digest.update(hashlib.sha256(path.read_bytes()).digest())
    if digest.hexdigest() != expected:
        sys.exit(f"Mali header checksum mismatch: {name} (got {digest.hexdigest()})")
PY
}

headers() (
    local deps=$1 tmp refresh=0
    mkdir -p "$deps/bcdec"
    tmp=$(mktemp -d "$deps/.headers.XXXXXX")
    trap 'rm -rf "$tmp"' EXIT
    headers_match "$deps" || refresh=1
    rm -f "$deps/.headers-version"
    if [ "$refresh" = 1 ] || [ ! -s "$deps/vulkan/include/vulkan/vk_layer.h" ]; then
        git -c advice.detachedHead=false clone -q --depth 1 -b "$SDK" https://github.com/KhronosGroup/Vulkan-Headers.git "$tmp/vulkan"
        test -s "$tmp/vulkan/include/vulkan/vk_layer.h"
        rm -rf "$deps/vulkan"
        mv "$tmp/vulkan" "$deps/vulkan"
    fi
    if [ "$refresh" = 1 ] || [ ! -s "$deps/spirv/include/spirv/unified1/spirv.h" ]; then
        git -c advice.detachedHead=false clone -q --depth 1 -b "$SDK" https://github.com/KhronosGroup/SPIRV-Headers.git "$tmp/spirv"
        test -s "$tmp/spirv/include/spirv/unified1/spirv.h"
        rm -rf "$deps/spirv"
        mv "$tmp/spirv" "$deps/spirv"
    fi
    if [ "$refresh" = 1 ] || [ ! -s "$deps/bcdec/bcdec.h" ]; then
        curl -sSfL --retry 5 --retry-all-errors -o "$tmp/bcdec.h" "$BCDEC"
        test -s "$tmp/bcdec.h"
        mv "$tmp/bcdec.h" "$deps/bcdec/bcdec.h"
    fi
    verify_headers "$deps"
    header_identity > "$tmp/version"
    mv "$tmp/version" "$deps/.headers-version"
)

build() {
    local deps=$1 out=$2
    if [ -z "${DROIDDECK_SRC:-}" ]; then
        DROIDDECK_SRC=${WORK:-$HERE/../../build/venus-vtest-work}/droiddeck
        "$HERE/fetch-droiddeck.sh" "$DROIDDECK_SRC"
    fi
    local layer=$DROIDDECK_SRC/tools/venus/layer
    for header in vulkan/include/vulkan/vk_layer.h spirv/include/spirv/unified1/spirv.h bcdec/bcdec.h; do
        if [ ! -s "$deps/$header" ]; then
            echo "Missing Mali compatibility layer header: $deps/$header (run headers first)" >&2
            exit 1
        fi
    done
    if ! headers_match "$deps"; then
        echo "Stale Mali compatibility layer header pins: $deps (run headers first)" >&2
        exit 1
    fi
    verify_headers "$deps"
    test -s "$layer/layer.c" || { echo "DroidDeck layer source not found at $layer" >&2; exit 1; }
    mkdir -p "$out/$(dirname "$LIBRARY")" "$out/$(dirname "$MANIFEST")"
    "$CC" -shared -fPIC -O2 -Wall -Wextra -Wno-unused-parameter -fvisibility=hidden -pthread \
        -Wl,-z,max-page-size=16384 \
        -I"$deps/vulkan/include" -I"$deps/spirv/include" -I"$deps/bcdec" \
        -o "$out/$LIBRARY" "$layer"/*.c
    "$STRIP" --strip-unneeded "$out/$LIBRARY"
    install -m644 "$layer/VkLayer_droiddeck_mali_compat.json" "$out/$MANIFEST"
}

case "${1:-}" in
    headers) [ $# -eq 2 ] || usage; headers "$2" ;;
    build) [ $# -eq 3 ] || usage; build "$2" "$3" ;;
    *) usage ;;
esac
