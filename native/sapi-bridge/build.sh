#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
OUT_DIR="${1:-$SCRIPT_DIR/out}"
mkdir -p "$OUT_DIR/x86" "$OUT_DIR/x64"

echo "Building 32-bit sapi.dll..."
i686-w64-mingw32-g++ -std=c++20 -O2 -Wall -Wextra -shared -static-libgcc -static-libstdc++ -Wl,--kill-at \
    -o "$OUT_DIR/x86/sapi.dll" \
    "$SCRIPT_DIR/sapi_bridge.cpp" -lws2_32 -lole32 -loleaut32 -luuid

echo "Building 64-bit sapi.dll..."
x86_64-w64-mingw32-g++ -std=c++20 -O2 -Wall -Wextra -shared -static-libgcc -static-libstdc++ \
    -o "$OUT_DIR/x64/sapi.dll" \
    "$SCRIPT_DIR/sapi_bridge.cpp" -lws2_32 -lole32 -loleaut32 -luuid

ls -lh "$OUT_DIR/x86" "$OUT_DIR/x64"
