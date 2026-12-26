#!/usr/bin/env bash
# Fetches DroidDeck at the commit pinned in pins.env into <dir> and applies VoxDeck's source
# changes to it: layer-bionic.patch (getprogname() on bionic) and layer-device-fix.patch (clear
# geometryStreams on a driver without geometry streams, so DXVK 1.10.3 can create its device).
# usage: tools/venus/fetch-droiddeck.sh <dir>
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
# shellcheck source=pins.env
source "$HERE/pins.env"
DEST=${1:?usage: fetch-droiddeck.sh <dir>}
PATCHES="$(cat "$HERE/layer-bionic.patch" "$HERE/layer-device-fix.patch" | sha256sum | cut -d' ' -f1)"
STAMP="$DROIDDECK_COMMIT $PATCHES"
mkdir -p "$(dirname "$DEST")"
if [ ! -f "$DEST/.voxdeck-pinned" ] || [ "$(cat "$DEST/.voxdeck-pinned")" != "$STAMP" ]; then
    rm -rf "$DEST"
    mkdir -p "$DEST"
    tarball="$DEST.tar.gz"
    curl -sSfL --retry 3 -o "$tarball" "https://github.com/$DROIDDECK_REPO/archive/$DROIDDECK_COMMIT.tar.gz"
    tar -xf "$tarball" -C "$DEST" --strip-components=1
    rm -f "$tarball"
    patch -s -d "$DEST" -p1 < "$HERE/layer-bionic.patch"
    patch -s -d "$DEST" -p1 < "$HERE/layer-device-fix.patch"
    printf '%s\n' "$STAMP" > "$DEST/.voxdeck-pinned"
fi
test -d "$DEST/tools/venus/layer"
