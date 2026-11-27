#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
OUT_DIR="${1:-$SCRIPT_DIR/out}"
mkdir -p "$OUT_DIR/x86" "$OUT_DIR/x64"

CFLAGS="-std=c11 -O2 -Wall -Wextra -shared -static-libgcc"

echo "Building 32-bit Windows PE speech bridge DLLs..."
i686-w64-mingw32-gcc $CFLAGS -Wl,--kill-at \
    -o "$OUT_DIR/x86/nvdaControllerClient32.dll" \
    "$SCRIPT_DIR/nvda_bridge.c" -lws2_32

i686-w64-mingw32-gcc $CFLAGS -Wl,--kill-at \
    -o "$OUT_DIR/x86/Tolk.dll" \
    "$SCRIPT_DIR/tolk_bridge.c" -lws2_32

echo "Building 64-bit Windows PE speech bridge DLLs..."
x86_64-w64-mingw32-gcc $CFLAGS \
    -o "$OUT_DIR/x64/nvdaControllerClient64.dll" \
    "$SCRIPT_DIR/nvda_bridge.c" -lws2_32

x86_64-w64-mingw32-gcc $CFLAGS \
    -o "$OUT_DIR/x64/Tolk.dll" \
    "$SCRIPT_DIR/tolk_bridge.c" -lws2_32

ls -lh "$OUT_DIR/x86" "$OUT_DIR/x64"
