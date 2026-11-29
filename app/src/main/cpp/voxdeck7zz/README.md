# Bundled 7zz for Audiogame Manager extraction

The file libvoxdeck7zz.so in app/src/main/jniLibs (per ABI) is the official 7-Zip
console binary (7zz), cross-compiled for Android. The Audiogame Manager
installer runs it for .7z game archives whose coder cascades (notably
BCJ2 in deep filter chains) cannot be decoded by Apache Commons
Compress, libarchive, or py7zr - verified 2026-11-29 against Bop It
Emulator, Tomb Hunter, Axel Pong, and others from the AGM catalog.

- Source: 7-Zip 26.06, https://github.com/ip7z/7zip/releases/download/26.06/7z2606-src.tar.xz
- License: LGPL-2.1-or-later (7-Zip), see the source distribution.
- Bundle built: CPP/7zip/Bundles/Alone2 (makefile.gcc)

## Rebuild recipe (per ABI)

Toolchain: Android NDK r27 clang, target API 26, static C++ runtime so
the binary only needs bionic system libraries at runtime.

arm64-v8a:

    make -f makefile.gcc       CC=<NDK>/bin/aarch64-linux-android26-clang       CXX=<NDK>/bin/aarch64-linux-android26-clang++       AR=<NDK>/bin/llvm-ar RANLIB=<NDK>/bin/llvm-ranlib       LIB2="" LDFLAGS="-static-libstdc++"

armeabi-v7a: same, with armv7a-linux-androideabi26-clang(++) and a
clean _o directory. Copy the resulting _o/7zz to
app/src/main/jniLibs/<abi>/libvoxdeck7zz.so.
