#!/usr/bin/env bash
# Rebuild MelonLoader's FEX/ARM64EC sequential Il2CppAssemblyGenerator.dll.
# Requires .NET SDK 10.x (tested with 10.0.405), git and sha256sum.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
HERE="$ROOT/tools/melonloader"
HASH_FILE="$HERE/binaries.sha256"
PATCH_DIR="$HERE/patches"
ASSET_REL="app/src/main/assets/voxdeck/melonloader/fex-sequential/Il2CppAssemblyGenerator.dll"
ASSET="$ROOT/$ASSET_REL"
UPSTREAM_URL="https://github.com/LavaGang/MelonLoader.git"
UPSTREAM_TAG="v0.7.5"
UPSTREAM_COMMIT="6accb4e133bb6d06169b39148ac1e9c89f109ef6"
EXPECTED_SIZE=49152
EXPECTED_SHA256="9652c951d1a4a659fd96ce0d37987927618fb8d9120205c7591f765d77c8c73c"

usage() {
    sed -n '2,3p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'
    cat <<'EOF'
Usage: tools/melonloader/rebuild-il2cpp-assembly-generator.sh [options]
  --verify-only   Check the staged DLL against binaries.sha256 without building
  --stage         Copy the built DLL into app/src/main/assets
  --output FILE   Copy the built DLL to FILE
  --work DIR      Build in a fresh DIR (default: temporary directory)
  --allow-diff    Report a size/SHA-256 mismatch without failing
  -h, --help      Show this help
EOF
}

log() { printf '== %s\n' "$*"; }
die() { printf 'ERROR: %s\n' "$*" >&2; exit 1; }
need_cmd() { command -v "$1" >/dev/null 2>&1 || die "required host command not found: $1"; }

VERIFY_ONLY=0
STAGE=0
ALLOW_DIFF=0
WORK_ARG=""
OUTPUT_ARG=""

while [[ $# -gt 0 ]]; do
    case "$1" in
        --verify-only) VERIFY_ONLY=1; shift ;;
        --stage) STAGE=1; shift ;;
        --allow-diff) ALLOW_DIFF=1; shift ;;
        --work) [[ $# -ge 2 ]] || { echo "missing value for --work" >&2; exit 2; }; WORK_ARG="$2"; shift 2 ;;
        --output) [[ $# -ge 2 ]] || { echo "missing value for --output" >&2; exit 2; }; OUTPUT_ARG="$2"; shift 2 ;;
        -h|--help) usage; exit 0 ;;
        *) echo "unknown argument: $1" >&2; exit 2 ;;
    esac
done

need_cmd sha256sum
need_cmd awk
[[ -f "$HASH_FILE" ]] || die "hash list not found: $HASH_FILE"

if (( VERIFY_ONLY )); then
    ( cd "$ROOT" && sha256sum -c "$HASH_FILE" ) || die "staged DLL does not match $HASH_FILE"
    log "OK: staged FEX sequential Il2CppAssemblyGenerator.dll matches $HASH_FILE"
    exit 0
fi

need_cmd git
DOTNET_BIN="${DOTNET:-dotnet}"
if [[ "$DOTNET_BIN" == */* ]]; then
    [[ -x "$DOTNET_BIN" ]] || die "dotnet executable not found: $DOTNET_BIN"
else
    need_cmd "$DOTNET_BIN"
fi
DOTNET_VERSION="$("$DOTNET_BIN" --version)"
case "$DOTNET_VERSION" in
    10.*) ;;
    *) die "requires .NET SDK 10.x (tested with 10.0.405), found $DOTNET_VERSION" ;;
esac
log "using .NET SDK $DOTNET_VERSION"

if [[ -n "$WORK_ARG" ]]; then
    mkdir -p "$WORK_ARG"
    WORK="$(cd "$WORK_ARG" && pwd)"
    SRC="$WORK/MelonLoader"
    [[ ! -e "$SRC" ]] || die "work directory already contains $SRC"
    CLEANUP=0
else
    WORK="$(mktemp -d "${TMPDIR:-/tmp}/voxdeck-melonloader.XXXXXX")"
    SRC="$WORK/MelonLoader"
    CLEANUP=1
    trap 'rm -rf "$WORK"' EXIT
fi

log "cloning MelonLoader $UPSTREAM_TAG"
git clone --quiet --depth 1 --branch "$UPSTREAM_TAG" "$UPSTREAM_URL" "$SRC"
ACTUAL_COMMIT="$(git -C "$SRC" rev-parse HEAD)"
[[ "$ACTUAL_COMMIT" == "$UPSTREAM_COMMIT" ]] || die "MelonLoader $UPSTREAM_TAG resolved to $ACTUAL_COMMIT, expected $UPSTREAM_COMMIT"

for patch in "$PATCH_DIR"/*.patch; do
    [[ -f "$patch" ]] || die "no patches found in $PATCH_DIR"
    log "applying $(basename "$patch")"
    git -C "$SRC" apply "$patch"
done

log "building Il2CppAssemblyGenerator.dll"
export DOTNET_CLI_TELEMETRY_OPTOUT=1
export DOTNET_SKIP_FIRST_TIME_EXPERIENCE=1
"$DOTNET_BIN" build "$SRC/Dependencies/Il2CppAssemblyGenerator/Il2CppAssemblyGenerator.csproj" \
    -c Release \
    -p:Version=0.7.5 \
    -p:SolutionDir="$SRC/" \
    -p:ForceRID=win-x64 \
    -p:Platform=x64 \
    -p:ContinuousIntegrationBuild=true \
    -v:minimal

BUILT="$SRC/Output/Release/win-x64/MelonLoader/Dependencies/Il2CppAssemblyGenerator/Il2CppAssemblyGenerator.dll"
[[ -f "$BUILT" ]] || die "build did not produce $BUILT"
SIZE="$(stat -c '%s' "$BUILT")"
HASH="$(sha256sum "$BUILT" | awk '{print $1}')"
log "built: $SIZE bytes, SHA-256 $HASH"

if [[ "$SIZE" != "$EXPECTED_SIZE" || "$HASH" != "$EXPECTED_SHA256" ]]; then
    if (( ALLOW_DIFF )); then
        printf 'WARNING: expected %s bytes and SHA-256 %s\n' "$EXPECTED_SIZE" "$EXPECTED_SHA256" >&2
    else
        die "built DLL does not match pinned size/SHA-256 ($EXPECTED_SIZE bytes, $EXPECTED_SHA256)"
    fi
fi

if [[ -n "$OUTPUT_ARG" ]]; then
    mkdir -p "$(dirname "$OUTPUT_ARG")"
    cp "$BUILT" "$OUTPUT_ARG"
    log "wrote $OUTPUT_ARG"
fi

if (( STAGE )); then
    mkdir -p "$(dirname "$ASSET")"
    cp "$BUILT" "$ASSET"
    log "staged $ASSET_REL ($(stat -c '%s' "$ASSET") bytes, SHA-256 $(sha256sum "$ASSET" | awk '{print $1}'))"
fi

if (( CLEANUP )); then
    log "OK: build complete"
fi
