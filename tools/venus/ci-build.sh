#!/usr/bin/env bash
# Rebuilds VoxDeck's Mali/Venus libraries from source at the revisions pinned in pins.env and puts
# them in app/src/main. Nothing is taken prebuilt: every file below is compiled here for
# arm64-v8a bionic.
#
#   assets/venus/libvulkan_virtio.so                  Mesa Venus ICD (Mesa + DroidDeck vtest patch)
#   assets/venus/linuxfs/usr/local/lib/droiddeck-mali/libVkLayer_droiddeck_mali_compat.so
#                                                     DroidDeck Mali compat layer (built with NDK)
#   assets/venus/linuxfs/usr/local/share/vulkan/implicit_layer.d/VkLayer_droiddeck_mali_compat.json
#                                                     DroidDeck layer manifest (same pinned commit)
#   jniLibs/arm64-v8a/libvirgl_test_server.so         virglrenderer vtest server launcher
#   jniLibs/arm64-v8a/libvirgl_render_server.so       virglrenderer vtest render server
#   jniLibs/arm64-v8a/libvenus_virglrenderer.so       DroidDeck-patched virglrenderer 1.3.0, renamed
#                                                     so VoxDeck's own libvirglrenderer.so is untouched
#   jniLibs/arm64-v8a/libepoxy.so                     libepoxy (virglrenderer dependency)
#
# The first three come from DroidDeck at DROIDDECK_COMMIT (pins.env); the rest are DroidDeck's
# patched virglrenderer plus Mesa, libepoxy and Vulkan-Headers at their pinned versions.
#
# Needs: ANDROID_NDK_HOME (VoxDeck's 27.3.13750724), meson, ninja, a python3 with
# mako/pyyaml/packaging first on PATH, patchelf (pip install patchelf), curl, tar, patch, git.
# usage: ANDROID_NDK_HOME=... tools/venus/ci-build.sh [--stage]
#        --stage copies the result into app/src/main (the Gradle task
#        refreshMaliVenusLibraries runs this before every release build).
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
REPO=$(cd "$HERE/../.." && pwd)
# shellcheck source=pins.env
source "$HERE/pins.env"
STAGE=0
case "${1:-}" in
    --stage) STAGE=1 ;;
    "") ;;
    *) echo "usage: $0 [--stage]" >&2; exit 2 ;;
esac
OUT=${OUT:-$REPO/build/venus-app}
WORK=${WORK:-$REPO/build/venus-ci}
NDK=${ANDROID_NDK_HOME:?set ANDROID_NDK_HOME to the NDK (VoxDeck pins 27.3.13750724)}
PATCHELF=${PATCHELF:-patchelf}
command -v "$PATCHELF" >/dev/null 2>&1 || {
    echo "patchelf not found on PATH (pip install patchelf, or set PATCHELF)" >&2
    exit 1
}
export WORK
mkdir -p "$WORK"

echo "[1/4] DroidDeck source at $DROIDDECK_COMMIT"
DD=$WORK/droiddeck
"$HERE/fetch-droiddeck.sh" "$DD"
export DROIDDECK_SRC=$DD

echo "[2/4] bionic Venus ICD (Mesa $MESA_VERSION + DroidDeck mesa-venus-vtest.patch)"
"$HERE/build-icd.sh" "$WORK/built"

echo "[3/4] bionic Mali compat layer (DroidDeck tools/venus/layer)"
"$HERE/build-layer.sh" headers "$WORK/headers"
"$HERE/build-layer.sh" build "$WORK/headers" "$WORK/built"

echo "[4/4] bionic vtest server (libepoxy $LIBEPOXY_VERSION + virglrenderer $VIRGLRENDERER_VERSION)"
WORK="$WORK/vtest" "$HERE/build-vtest.sh" "$WORK/vtest-out"

echo "assembling $OUT"
rm -rf "$OUT"
mkdir -p "$OUT/jniLibs/arm64-v8a" \
    "$OUT/assets/venus/linuxfs/usr/local/lib/droiddeck-mali" \
    "$OUT/assets/venus/linuxfs/usr/local/share/vulkan/implicit_layer.d"
cp "$WORK/built/libvulkan_virtio.so" "$OUT/assets/venus/libvulkan_virtio.so"
cp "$WORK/built/usr/local/lib/droiddeck-mali/libVkLayer_droiddeck_mali_compat.so" \
    "$OUT/assets/venus/linuxfs/usr/local/lib/droiddeck-mali/"
cp "$DD/tools/venus/layer/VkLayer_droiddeck_mali_compat.json" \
    "$OUT/assets/venus/linuxfs/usr/local/share/vulkan/implicit_layer.d/"

J=$OUT/jniLibs/arm64-v8a
V=$WORK/vtest-out
# Rename the bundled libvirglrenderer so it never replaces VoxDeck's libvirglrenderer.so.
cp "$V/libvirglrenderer.so" "$J/libvenus_virglrenderer.so"
"$PATCHELF" --set-soname libvenus_virglrenderer.so "$J/libvenus_virglrenderer.so"
cp "$V/virgl_test_server" "$J/libvirgl_test_server.so"
"$PATCHELF" --replace-needed libvirglrenderer.so libvenus_virglrenderer.so "$J/libvirgl_test_server.so"
cp "$V/virgl_render_server" "$J/libvirgl_render_server.so"
cp "$V/libepoxy.so" "$J/libepoxy.so"

if [ "$STAGE" = 1 ]; then
    DEST=$REPO/app/src/main
    rm -rf "$DEST/assets/venus"
    mkdir -p "$DEST/assets/venus" "$DEST/jniLibs/arm64-v8a"
    cp -r "$OUT/assets/venus/." "$DEST/assets/venus/"
    cp "$J"/*.so "$DEST/jniLibs/arm64-v8a/"
    echo "staged into app/src/main (assets/venus and jniLibs/arm64-v8a)"
fi

(
    cd "$OUT"
    find . -type f | sort | tar --owner=0 --group=0 --numeric-owner --sort=name -cf - . \
        | zstd -19 -T0 -q -o "$WORK/venus.tzst"
)
sha256sum "$WORK/venus.tzst"
echo "done: $OUT"
