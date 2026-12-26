#!/usr/bin/env bash
# Build libhostvkprobe.so (arm64 bionic, 16 KB-aligned) and stage it in the APK's jniLibs.
# Needs the Android NDK (VoxDeck pins 27.3.13750724):
#   ANDROID_NDK_HOME=/path/to/ndk tools/hostvkprobe/build.sh
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
NDK="${ANDROID_NDK_HOME:-${ANDROID_HOME:-$HOME/Android/Sdk}/ndk/27.3.13750724}"
CC="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android29-clang"
STRIP="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip"
SRC="$ROOT/tools/hostvkprobe/hostvkprobe.c"
OUT_DIR="$ROOT/app/src/modern/jniLibs/arm64-v8a"
OUT="$OUT_DIR/libhostvkprobe.so"

[ -x "$CC" ] || { echo "error: NDK compiler not found at $CC (set ANDROID_NDK_HOME)" >&2; exit 1; }
mkdir -p "$OUT_DIR"
"$CC" -shared -fPIC -O2 -Wall -Wextra -Werror \
    -Wl,-soname,libhostvkprobe.so -Wl,-z,max-page-size=16384 \
    -o "$OUT" "$SRC" -ldl
"$STRIP" --strip-unneeded "$OUT"
echo "built $OUT"
