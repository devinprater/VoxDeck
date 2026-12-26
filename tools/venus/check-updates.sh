#!/usr/bin/env bash
# Reports when the Mali/Venus source pins in pins.env are behind upstream. Informational; exits 1
# when DroidDeck's tools/venus or tools/gamescope changed since the pinned commit.
# Checks: DroidDeck main, DroidDeck-Components' newest release with venus.tzst (reference tag),
# Mesa, virglrenderer, libepoxy and Vulkan-Headers' newest tags.
# Needs curl and python3. Set GITHUB_TOKEN to raise GitHub API rate limits.
# usage: tools/venus/check-updates.sh
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
# shellcheck source=pins.env
set -a
source "$HERE/pins.env"
set +a
python3 - <<'PY'
import json
import os
import re
import sys
import urllib.request

token = os.environ.get("GITHUB_TOKEN") or os.environ.get("GH_TOKEN")
notes = []
behind = []


def get(url):
    req = urllib.request.Request(
        url,
        headers={"Accept": "application/vnd.github+json", "User-Agent": "VoxDeck-mali-venus-check"},
    )
    if token and "api.github.com" in url:
        req.add_header("Authorization", "Bearer " + token)
    with urllib.request.urlopen(req, timeout=25) as response:
        return json.load(response)


def github_file(path, default=None):
    try:
        with open(path, encoding="utf-8") as f:
            return f.read()
    except OSError:
        return default


repo = os.environ["DROIDDECK_REPO"]
pinned = os.environ["DROIDDECK_COMMIT"]
try:
    main = get(f"https://api.github.com/repos/{repo}/commits/main")["sha"]
    if main == pinned:
        print(f"ok    DroidDeck commit: tools/venus and tools/gamescope at main ({pinned[:12]})")
    else:
        compare = get(f"https://api.github.com/repos/{repo}/compare/{pinned}...{main}")
        touched = [
            f["filename"]
            for f in compare.get("files", [])
            if f["filename"].startswith(("tools/venus/", "tools/gamescope/"))
        ]
        if touched:
            behind.append(
                f"DroidDeck: main is {main[:12]}, pinned is {pinned[:12]}; "
                f"{len(touched)} file(s) changed under tools/venus or tools/gamescope "
                f"(e.g. {', '.join(touched[:3])}). Bump DROIDDECK_COMMIT, then rebuild."
            )
        else:
            print(f"ok    DroidDeck commit: main {main[:12]} has no tools/venus or tools/gamescope changes since {pinned[:12]}")
except Exception as exc:  # noqa: BLE001
    print(f"warn  DroidDeck commit: could not check ({exc})")

ddc_repo = os.environ["DROIDDECK_COMPONENTS_REPO"]
ddc_tag = os.environ["DROIDDECK_COMPONENTS_TAG"]
try:
    releases = get(f"https://api.github.com/repos/{ddc_repo}/releases?per_page=100")
    venus = [r["tag_name"] for r in releases if any(a["name"] == "venus.tzst" for a in r.get("assets", []))]
    if venus and venus[0] != ddc_tag:
        notes.append(
            f"DroidDeck-Components: newest release with venus.tzst is {venus[0]}; the reference tag "
            f"is {ddc_tag}. VoxDeck builds these from source now; check {venus[0]} for new "
            f"virglrenderer patches to port."
        )
    else:
        print(f"ok    DroidDeck-Components reference release: {ddc_tag}")
except Exception as exc:  # noqa: BLE001
    print(f"warn  DroidDeck-Components: could not check ({exc})")


def gitlab_latest(project):
    tags = get(f"https://gitlab.freedesktop.org/api/v4/projects/{project}/repository/tags?per_page=20")
    return [t["name"] for t in tags]


def parse_version(text):
    match = re.search(r"(\d+(?:\.\d+)+)", text)
    return tuple(int(part) for part in match.group(1).split(".")) if match else None


def check_tag(label, versions, pinned_version):
    parsed = [(parse_version(v), v) for v in versions]
    parsed = [(version, name) for version, name in parsed if version]
    if not parsed:
        notes.append(f"{label}: could not read upstream tags")
        return
    newest, newest_name = max(parsed)
    pinned_parsed = parse_version(pinned_version)
    if pinned_parsed is None:
        notes.append(f"{label}: pinned version {pinned_version} is not a version number")
    elif newest > pinned_parsed + (0,) * max(0, len(newest) - len(pinned_parsed)):
        notes.append(f"{label}: pinned {pinned_version}, newest upstream tag is {newest_name}")
    else:
        print(f"ok    {label}: {pinned_version} is the newest tag ({newest_name})")


try:
    mesa_tags = [t.removeprefix("mesa-") for t in gitlab_latest("mesa%2Fmesa")]
    check_tag("Mesa", mesa_tags, os.environ["MESA_VERSION"])
except Exception as exc:  # noqa: BLE001
    print(f"warn  Mesa: could not check ({exc})")
try:
    virgl_tags = [t.removeprefix("virglrenderer-") for t in gitlab_latest("virgl%2Fvirglrenderer")]
    check_tag("virglrenderer", virgl_tags, os.environ["VIRGLRENDERER_VERSION"])
except Exception as exc:  # noqa: BLE001
    print(f"warn  virglrenderer: could not check ({exc})")
for label, repo_slug, pinned_version in (
    ("libepoxy", "anholt/libepoxy", os.environ["LIBEPOXY_VERSION"]),
    ("Vulkan-Headers", "KhronosGroup/Vulkan-Headers", os.environ["VULKAN_HEADERS_VERSION"]),
):
    try:
        tags = [t["name"] for t in get(f"https://api.github.com/repos/{repo_slug}/tags?per_page=100")]
        check_tag(label, tags, pinned_version)
    except Exception as exc:  # noqa: BLE001
        print(f"warn  {label}: could not check ({exc})")

for note in notes:
    print(f"note  {note}")
for item in behind:
    print(f"BEHIND {item}")
if behind:
    sys.exit(1)
PY
