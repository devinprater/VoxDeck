#!/usr/bin/env bash
# Rebuilds VoxDeck's Venus component into a venus.tzst rooted at app/src/main:
#   assets/venus/libvulkan_virtio.so                  bionic Mesa 26.2.5 Venus ICD (built here)
#   assets/venus/linuxfs/usr/local/lib/droiddeck-mali/libVkLayer_droiddeck_mali_compat.so
#                                                     bionic Mali compat layer (built here)
#   assets/venus/linuxfs/usr/local/share/vulkan/implicit_layer.d/VkLayer_droiddeck_mali_compat.json
#   jniLibs/arm64-v8a/libvirgl_test_server.so         bionic vtest server (DroidDeck-Components)
#   jniLibs/arm64-v8a/libvirgl_render_server.so       bionic render server (DroidDeck-Components)
#   jniLibs/arm64-v8a/libvenus_virglrenderer.so       DroidDeck libvirglrenderer.so, renamed so
#                                                     VoxDeck's own libvirglrenderer.so is untouched
#   jniLibs/arm64-v8a/libepoxy.so                     bionic libepoxy (DroidDeck-Components)
#
# The first two are built in this workspace. The virglrenderer 1.3.0 vtest server binaries are the
# verified prebuilt bionic files from the DroidDeck-Components release in release.env.
#
# Needs: ANDROID_NDK_HOME, meson/ninja/python3 (mako) on PATH, patchelf, zstd, IMAGE_LIBS pointing
# at an extracted VoxDeck imagefs/usr/lib (imagefs_bionic.txz), Docker not needed.
# usage: IMAGE_LIBS=/path/to/imagefs/usr/lib tools/venus/ci-build.sh
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
REPO=$(cd "$HERE/../.." && pwd)
# shellcheck source=release.env
source "$HERE/release.env"
OUT=${OUT:-$REPO/build/venus-app}
WORK=${WORK:-$REPO/build/venus-ci}
PATCHELF=${PATCHELF:-patchelf}
: "${IMAGE_LIBS:?set IMAGE_LIBS to the extracted VoxDeck imagefs/usr/lib}"
: "${ANDROID_NDK_HOME:?set ANDROID_NDK_HOME}"
mkdir -p "$WORK"

echo "[1/4] DroidDeck-Components $VENUS_TAG"
ARCHIVE=$WORK/venus.tzst
if [ ! -s "$ARCHIVE" ]; then
    curl -sSfL -o "$ARCHIVE" "https://github.com/$VENUS_REPO/releases/download/$VENUS_TAG/venus.tzst"
fi
echo "$VENUS_SHA256  $ARCHIVE" | sha256sum -c -
rm -rf "$WORK/prebuilt"
mkdir -p "$WORK/prebuilt"
zstd -dc "$ARCHIVE" | tar -xf - -C "$WORK/prebuilt"
ORIG=$WORK/prebuilt/jniLibs/arm64-v8a
test -s "$ORIG/libvirgl_test_server.so"
test -s "$ORIG/libvirgl_render_server.so"
test -s "$ORIG/libvirglrenderer.so"
test -s "$ORIG/libepoxy.so"

echo "[2/4] bionic Venus ICD (Mesa $MESA_VERSION + mesa-venus-vtest.patch)"
IMAGE_LIBS="$IMAGE_LIBS" "$HERE/build-icd.sh" "$WORK/built"

echo "[3/4] bionic Mali compat layer"
"$HERE/build-layer.sh" headers "$WORK/headers"
"$HERE/build-layer.sh" build "$WORK/headers" "$WORK/built"

echo "[4/4] assembling $OUT"
rm -rf "$OUT"
mkdir -p "$OUT/jniLibs/arm64-v8a" \
    "$OUT/assets/venus/linuxfs/usr/local/lib/droiddeck-mali" \
    "$OUT/assets/venus/linuxfs/usr/local/share/vulkan/implicit_layer.d"
cp "$WORK/built/libvulkan_virtio.so" "$OUT/assets/venus/libvulkan_virtio.so"
cp "$WORK/built/usr/local/lib/droiddeck-mali/libVkLayer_droiddeck_mali_compat.so" \
    "$OUT/assets/venus/linuxfs/usr/local/lib/droiddeck-mali/"
cp "$HERE/layer/VkLayer_droiddeck_mali_compat.json" \
    "$OUT/assets/venus/linuxfs/usr/local/share/vulkan/implicit_layer.d/"

# Rename the bundled libvirglrenderer so it never replaces VoxDeck's libvirglrenderer.so.
cp "$ORIG/libvirglrenderer.so" "$OUT/jniLibs/arm64-v8a/libvenus_virglrenderer.so"
"$PATCHELF" --set-soname libvenus_virglrenderer.so "$OUT/jniLibs/arm64-v8a/libvenus_virglrenderer.so"
cp "$ORIG/libvirgl_test_server.so" "$OUT/jniLibs/arm64-v8a/libvirgl_test_server.so"
"$PATCHELF" --replace-needed libvirglrenderer.so libvenus_virglrenderer.so "$OUT/jniLibs/arm64-v8a/libvirgl_test_server.so"
cp "$ORIG/libvirgl_render_server.so" "$ORIG/libepoxy.so" "$OUT/jniLibs/arm64-v8a/"

(
    cd "$OUT"
    find . -type f | sort | tar --owner=0 --group=0 --numeric-owner --sort=name -cf - . \
        | zstd -19 -T0 -q -o "$WORK/venus.tzst"
)
sha256sum "$WORK/venus.tzst"
echo "copy $OUT/assets/venus and $OUT/jniLibs into app/src/main (or extract $WORK/venus.tzst there)"
