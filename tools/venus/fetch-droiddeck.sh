#!/usr/bin/env bash
# Fetches DroidDeck at the commit pinned in pins.env into <dir> and applies VoxDeck's only source
# change, layer-bionic.patch (the Mali compat layer uses getprogname() on bionic).
# usage: tools/venus/fetch-droiddeck.sh <dir>
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
# shellcheck source=pins.env
source "$HERE/pins.env"
DEST=${1:?usage: fetch-droiddeck.sh <dir>}
mkdir -p "$(dirname "$DEST")"
if [ ! -f "$DEST/.voxdeck-pinned" ] || [ "$(cat "$DEST/.voxdeck-pinned")" != "$DROIDDECK_COMMIT" ]; then
    rm -rf "$DEST"
    mkdir -p "$DEST"
    tarball="$DEST.tar.gz"
    curl -sSfL --retry 3 -o "$tarball" "https://github.com/$DROIDDECK_REPO/archive/$DROIDDECK_COMMIT.tar.gz"
    tar -xf "$tarball" -C "$DEST" --strip-components=1
    rm -f "$tarball"
    patch -s -d "$DEST" -p1 < "$HERE/layer-bionic.patch"
    printf '%s\n' "$DROIDDECK_COMMIT" > "$DEST/.voxdeck-pinned"
fi
test -d "$DEST/tools/venus/layer"
