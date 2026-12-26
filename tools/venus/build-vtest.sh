#!/usr/bin/env bash
# Builds the Android-side (bionic arm64-v8a) vtest server pieces from source with the NDK:
# libepoxy + Vulkan-Headers, then virglrenderer (venus + vtest) with DroidDeck's patches.
# Ported from the Android-side half of DroidDeck's tools/venus/ci-build.sh; VoxDeck runs it for
# bionic only (DroidDeck's ICD is glibc and is replaced by build-icd.sh here).
#
# Output in <out-dir>: virgl_test_server, virgl_render_server, libvirglrenderer.so, libepoxy.so
# Needs: ANDROID_NDK_HOME, meson + ninja + python3 (mako, pyyaml, packaging) first on PATH,
# git, patch. Sources are cached under WORK (default build/venus-vtest-work).
# usage: ANDROID_NDK_HOME=... tools/venus/build-vtest.sh <out-dir>
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
# shellcheck source=pins.env
source "$HERE/pins.env"
OUT=${1:?usage: build-vtest.sh <out-dir>}
WORK=${WORK:-$HERE/../../build/venus-vtest-work}
NDK=${ANDROID_NDK_HOME:?set ANDROID_NDK_HOME to the NDK (VoxDeck pins 27.3.13750724)}
TC=$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin
[ -x "$TC/aarch64-linux-android29-clang" ] || { echo "NDK clang not found under $TC" >&2; exit 1; }
API=29

if [ -z "${DROIDDECK_SRC:-}" ]; then
    DROIDDECK_SRC=$WORK/droiddeck
    "$HERE/fetch-droiddeck.sh" "$DROIDDECK_SRC"
fi

A=$WORK/android
AOUT=$A/out
mkdir -p "$A/cross" "$A/compat/log" "$A/compat/cutils" "$AOUT/lib/pkgconfig" "$OUT"
cd "$A"

if [ ! -d libepoxy/.git ]; then
    rm -rf libepoxy
    git clone -q --depth 1 -b "$LIBEPOXY_VERSION" "$LIBEPOXY_REPO" libepoxy
fi
if [ ! -d Vulkan-Headers/.git ]; then
    rm -rf Vulkan-Headers
    git clone -q --depth 1 -b "v$VULKAN_HEADERS_VERSION" "$VULKAN_HEADERS_REPO" Vulkan-Headers
fi
if [ ! -d virglrenderer/.git ]; then
    rm -rf virglrenderer
    git clone -q --depth 1 -b "virglrenderer-$VIRGLRENDERER_VERSION" "$VIRGLRENDERER_REPO" virglrenderer
fi
if [ ! -f virglrenderer/.voxdeck-patched ]; then
    git -C virglrenderer apply "$DROIDDECK_SRC/tools/venus/virglrenderer-android.patch"
    git -C virglrenderer apply "$DROIDDECK_SRC/tools/venus/virglrenderer-destroy-unknown-pipeline.patch"
    git -C virglrenderer apply "$DROIDDECK_SRC/tools/venus/virglrenderer-destroy-mutex-after-objects.patch"
    touch virglrenderer/.voxdeck-patched
fi

cat > compat/log/log.h <<'EOC'
#pragma once
#include <android/log.h>
#define LOG_PRI(prio, tag, ...) __android_log_print(prio, tag, __VA_ARGS__)
EOC
cat > compat/cutils/properties.h <<'EOC'
#pragma once
#include <string.h>
#include <sys/system_properties.h>
#define PROPERTY_VALUE_MAX PROP_VALUE_MAX
#define PROPERTY_KEY_MAX 32
static inline int property_get(const char *key, char *value, const char *def)
{
   int len = __system_property_get(key, value);
   if (len <= 0 && def) { strcpy(value, def); len = (int)strlen(def); }
   return len;
}
EOC

cat > "$AOUT/lib/pkgconfig/vulkan.pc" <<EOC
prefix=$A/Vulkan-Headers
includedir=\${prefix}/include
Name: vulkan
Description: Vulkan headers
Version: $VULKAN_HEADERS_VERSION
Cflags: -I\${includedir}
Libs: -lvulkan
EOC

cat > cross/android.ini <<EOC
[binaries]
c = '$TC/aarch64-linux-android$API-clang'
cpp = '$TC/aarch64-linux-android$API-clang++'
ar = '$TC/llvm-ar'
strip = '$TC/llvm-strip'
pkg-config = '/usr/bin/pkg-config'
[built-in options]
c_args = ['-I$A/Vulkan-Headers/include', '-I$A/compat']
c_link_args = ['-llog', '-lnativewindow', '-L$AOUT/lib', '-Wl,-rpath=__DOLLAR__ORIGIN', '-Wl,-z,max-page-size=16384']
cpp_link_args = ['-L$AOUT/lib', '-Wl,-rpath=__DOLLAR__ORIGIN', '-Wl,-z,max-page-size=16384']
[properties]
pkg_config_libdir = '$AOUT/lib/pkgconfig'
[host_machine]
system = 'android'
cpu_family = 'aarch64'
cpu = 'armv8'
endian = 'little'
EOC
python3 - cross/android.ini <<'PY'
import sys
path = sys.argv[1]
text = open(path).read().replace("__DOLLAR__", "$")
open(path, "w").write(text)
PY

export PKG_CONFIG_LIBDIR=$AOUT/lib/pkgconfig PKG_CONFIG_PATH=
rm -rf epoxy-build virgl-build
meson setup epoxy-build libepoxy --cross-file cross/android.ini --prefix="$AOUT" --libdir=lib \
    --buildtype=release -Degl=yes -Dglx=no -Dx11=false -Dtests=false
ninja -C epoxy-build install
# Link virglrenderer against libepoxy through the -L in the cross file, not through a -L in
# epoxy.pc. This meson otherwise adds an automatic $ORIGIN build rpath for the installed
# libepoxy; ninja expands the unescaped $ORIGIN to nothing, leaving an empty -Wl,-rpath, that
# swallows the next link input (src/gallium/libgallium.a) and breaks the link.
sed -i 's#-L${libdir} ##' "$AOUT/lib/pkgconfig/epoxy.pc"
meson setup virgl-build virglrenderer --cross-file cross/android.ini --prefix="$AOUT" --libdir=lib \
    --buildtype=release -Dvenus=true -Dplatforms=auto -Drender-server-worker=thread \
    -Dvulkan-dload=true -Dcheck-gl-errors=false -Dtests=false
ninja -C virgl-build install

cp "$AOUT/bin/virgl_test_server" "$OUT/virgl_test_server"
cp "$AOUT/libexec/virgl_render_server" "$OUT/virgl_render_server"
cp "$AOUT/lib/libvirglrenderer.so" "$AOUT/lib/libepoxy.so" "$OUT/"
for f in "$OUT/virgl_test_server" "$OUT/virgl_render_server" "$OUT/libvirglrenderer.so" "$OUT/libepoxy.so"; do
    "$TC/llvm-strip" --strip-unneeded "$f"
done
echo "built vtest server: libepoxy $LIBEPOXY_VERSION, virglrenderer $VIRGLRENDERER_VERSION (DroidDeck $DROIDDECK_COMMIT)"
