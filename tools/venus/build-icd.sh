#!/usr/bin/env bash
# Builds Mesa 26.2.5's Venus ICD (libvulkan_virtio.so) for VoxDeck's modern bionic container.
#
# DroidDeck builds this ICD with glibc (tools/venus/ci-build.sh runs Debian in Docker). VoxDeck's
# modern container is bionic, so the same Mesa source and tools/venus/mesa-venus-vtest.patch are
# built here with the NDK, against VoxDeck's bionic X11 libraries (imagefs/usr/lib) and the
# build-time X11 headers from zchwen-stack/Virtio-Venus-for-Android (fetched at a pinned commit).
# The Android version script normally exports only HMI; it is extended with the vk_icd* entry
# points so the Khronos loader in imagefs loads the library as an ICD.
#
# Needs: ANDROID_NDK_HOME (VoxDeck's NDK 27.3.13750724), meson, ninja and a python3 with
# mako/pyyaml/packaging first on PATH, plus curl, tar and patch.
# usage: IMAGE_LIBS=/path/to/imagefs/usr/lib tools/venus/build-icd.sh [out-dir]
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
REPO=$(cd "$HERE/../.." && pwd)
OUT=${1:-$REPO/build/venus}
WORK=${WORK:-$REPO/build/venus-icd-work}
IMAGE_LIBS=${IMAGE_LIBS:?set IMAGE_LIBS to the extracted VoxDeck imagefs/usr/lib}
NDK=${ANDROID_NDK_HOME:?set ANDROID_NDK_HOME}
TC=$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin
MESA_VERSION=26.2.5
HELPERS_COMMIT=e2b7b16b1f3698c1d739f4b61eca0e191c2a76b6
X11=$WORK/x11-headers

mkdir -p "$WORK" "$OUT"

if [ ! -s "$WORK/x11-headers/xcb/xcb.h" ]; then
    curl -sSfL -o "$WORK/venus-helpers.tar.gz" \
        "https://github.com/zchwen-stack/Virtio-Venus-for-Android/archive/$HELPERS_COMMIT.tar.gz"
    rm -rf "$WORK/venus-helpers" "$X11"
    mkdir -p "$WORK/venus-helpers"
    tar -xf "$WORK/venus-helpers.tar.gz" -C "$WORK/venus-helpers" --strip-components=1 \
        "Virtio-Venus-for-Android-$HELPERS_COMMIT/build-helpers/x11-headers"
    mv "$WORK/venus-helpers/build-helpers/x11-headers" "$X11"
    rm -rf "$WORK/venus-helpers" "$WORK/venus-helpers.tar.gz"
fi

if [ ! -d "$WORK/mesa-$MESA_VERSION" ]; then
    curl -sSL -o "$WORK/mesa.tar.xz" "https://archive.mesa3d.org/mesa-$MESA_VERSION.tar.xz"
    tar -xf "$WORK/mesa.tar.xz" -C "$WORK"
    rm -f "$WORK/mesa.tar.xz"
fi
SRC=$WORK/mesa-$MESA_VERSION

if [ ! -f "$SRC/.voxdeck-patched" ]; then
    patch -d "$SRC" -p1 < "$HERE/mesa-venus-vtest.patch"
    python3 - "$SRC/src/vulkan/vulkan-android.sym" <<'PY'
import sys

path = sys.argv[1]
text = open(path).read()
anchor = "\t\tHMI;\n"
if "vk_icdGetInstanceProcAddr" not in text:
    if anchor not in text:
        sys.exit("unexpected vulkan-android.sym layout")
    text = text.replace(
        anchor,
        anchor
        + "\t\tvk_icdGetInstanceProcAddr;\n"
        + "\t\tvk_icdGetPhysicalDeviceProcAddr;\n"
        + "\t\tvk_icdNegotiateLoaderICDInterfaceVersion;\n",
    )
    open(path, "w").write(text)
PY
    touch "$SRC/.voxdeck-patched"
fi

PC=$WORK/pc
mkdir -p "$PC"
mk() {
    local name=$1 ver=$2 libs=$3
    cat > "$PC/$name.pc" <<EOF
prefix=/usr
exec_prefix=\${prefix}
includedir=$X11
Name: $name
Description: bionic x11 build headers for VoxDeck's Venus ICD
Version: $ver
Cflags: -I\${includedir}
Libs: -L$IMAGE_LIBS $libs
EOF
}
mk xcb 1.16.1 "-lxcb"
mk xcb-randr 1.16.1 "-lxcb-randr -lxcb"
mk x11-xcb 1.8.1 "-lX11-xcb -lX11"
mk xcb-dri3 1.16.1 "-lxcb-dri3 -lxcb"
mk xcb-present 1.16.1 "-lxcb-present -lxcb"
mk xcb-xfixes 1.16.1 "-lxcb-xfixes -lxcb"
mk xcb-sync 1.16.1 "-lxcb-sync -lxcb"
mk xcb-shm 1.16.1 "-lxcb-shm -lxcb"
mk xshmfence 1.3.2 "-lxshmfence"

cat > "$WORK/cross.ini" <<EOF
[binaries]
ar = '$TC/llvm-ar'
c = '$TC/aarch64-linux-android29-clang'
cpp = ['$TC/aarch64-linux-android29-clang++', '-fno-exceptions', '-fno-unwind-tables', '-fno-asynchronous-unwind-tables']
strip = '$TC/llvm-strip'
pkg-config = '/usr/bin/pkg-config'
[built-in options]
c_args = ['-idirafter', '$X11']
cpp_args = ['-idirafter', '$X11']
c_link_args = ['-Wl,-z,max-page-size=16384']
cpp_link_args = ['-static-libstdc++', '-Wl,-z,max-page-size=16384']
[properties]
pkg_config_libdir = '$PC'
[host_machine]
system = 'android'
cpu_family = 'aarch64'
cpu = 'armv8'
endian = 'little'
EOF

rm -rf "$WORK/out"
meson setup "$WORK/out" "$SRC" --cross-file "$WORK/cross.ini" --buildtype release -Db_ndebug=true --strip \
    --force-fallback-for=libdrm \
    -Dplatforms=android,x11 -Dplatform-sdk-version=29 -Dandroid-stub=true \
    -Dandroid-libbacktrace=disabled -Dandroid-libperfetto=disabled \
    -Dvulkan-drivers=virtio -Dgallium-drivers= -Dllvm=disabled \
    -Dglx=disabled -Degl=disabled -Dgbm=disabled -Dopengl=false -Dgles1=disabled -Dgles2=disabled \
    -Dzstd=disabled -Dxmlconfig=disabled -Dvideo-codecs= \
    -Dvulkan-layers= -Dtools= -Dbuild-tests=false -Dvalgrind=disabled -Dlibunwind=disabled \
    -Dallow-fallback-for=libdrm -Dlibdrm:default_library=static -Dxlib-lease=disabled
ninja -C "$WORK/out" src/virtio/vulkan/libvulkan_virtio.so
"$TC/llvm-strip" --strip-unneeded -o "$OUT/libvulkan_virtio.so" "$WORK/out/src/virtio/vulkan/libvulkan_virtio.so"
echo "built $OUT/libvulkan_virtio.so"
