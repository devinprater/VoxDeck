#!/usr/bin/env python3
"""
Converts Stormux audiogame-manager's .install/*.sh recipes and .includes/ipfs.sh
into a clean JSON catalog bundled into VoxDeck (app/src/main/assets/voxdeck/agm-catalog.json).
"""

import json
import os
import re
import subprocess
import sys
from pathlib import Path


DEFAULT_IPFS_GATEWAY = "https://ipfs.stormux.org"


def git_show(repo: Path, ref: str) -> str:
    res = subprocess.run(
        ["git", "-C", str(repo), "show", ref],
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        check=True,
    )
    return res.stdout


def parse_ipfs_map(repo: Path) -> dict[str, str]:
    text = git_show(repo, "HEAD:.includes/ipfs.sh")
    mapping: dict[str, str] = {}
    for m in re.finditer(r'\[([^\]]+)\]="([^"]+)"', text):
        key = m.group(1).strip()
        val = m.group(2).replace("${ipfsGateway}", DEFAULT_IPFS_GATEWAY)
        mapping[key] = val
    return mapping


def resolve_vars(s: str, ipfs_map: dict[str, str], local_vars: dict[str, str]) -> str:
    def repl_ipfs(m: re.Match[str]) -> str:
        key = m.group(1).strip().strip('"').strip("'")
        return ipfs_map.get(key, m.group(0))

    s = re.sub(r'\$\{ipfs\[([^\]]+)\]\}', repl_ipfs, s)
    s = s.replace("${ipfsGateway}", DEFAULT_IPFS_GATEWAY)
    for k, v in local_vars.items():
        s = s.replace(f"${{{k}}}", v).replace(f"${k}", v)
    return s


def parse_recipe(name: str, script: str, ipfs_map: dict[str, str]) -> dict:
    # Collect simple variable assignments like foo="bar" or foo=1.2.3
    # (unquoted values must not start with $ or a quote, so runtime values
    # like deleteMusic=$? are not mistaken for constants)
    local_vars: dict[str, str] = {}
    for m in re.finditer(r'^(?:export\s+)?([A-Za-z_][A-Za-z0-9_]*)=(?:"([^"\n]*)"|([^\s"\'$][^\s"\']*))', script, re.MULTILINE):
        local_vars[m.group(1)] = m.group(2) if m.group(2) is not None else m.group(3)

    # Extract download URLs (including line continuations)
    joined = re.sub(r'\\\r?\n\s*', ' ', script)
    downloads: list[str] = []
    for m in re.finditer(r'^\s*download\s+(.+)$', joined, re.MULTILINE):
        args_str = m.group(1)
        for token in re.findall(r'"([^"]+)"|\'([^\']+)\'|(https?://\S+)', args_str):
            raw_url = token[0] or token[1] or token[2]
            resolved = resolve_vars(raw_url, ipfs_map, local_vars)
            if resolved.startswith("http://") or resolved.startswith("https://"):
                if resolved not in downloads:
                    downloads.append(resolved)

    # Also catch explicit curl -L --output ... "<url>"
    for m in re.finditer(r'curl\b[^\n]*?(https?://[^\s"\']+)', joined):
        url = resolve_vars(m.group(1), ipfs_map, local_vars)
        if url not in downloads:
            downloads.append(url)

    # Extract winetricks / bottle dependencies
    verbs: list[str] = []
    for m in re.finditer(r'install_wine_bottle\s+([^\n#;]+)', joined):
        for v in m.group(1).split():
            v = v.strip().strip('"').strip("'")
            if v and not v.startswith("$") and v not in verbs:
                verbs.append(v)
    for m in re.finditer(r'install_proton_winetricks_verb\s+([A-Za-z0-9_=-]+)', joined):
        v = m.group(1)
        if v not in verbs:
            verbs.append(v)

    # Extract add_launcher target executable
    launcher_exe = ""
    m_launch = re.search(r'add_launcher\s+"([^"]+)"|add_launcher\s+\'([^\']+)\'', joined)
    if m_launch:
        launcher_exe = resolve_vars(m_launch.group(1) or m_launch.group(2), ipfs_map, local_vars)

    # Determine install type
    install_type = "archive"
    primary_url = downloads[0] if downloads else ""
    lower_primary = primary_url.lower()
    if any(lower_primary.split("?")[0].endswith(ext) or f"filename=" in lower_primary and lower_primary.endswith(ext)
           for ext in (".exe", ".msi")):
        install_type = "installer_exe"
    elif "unzip" in script or ".zip" in lower_primary:
        install_type = "zip"
    elif "7z" in script or ".7z" in lower_primary or ".rar" in lower_primary:
        install_type = "7z"
    elif re.search(r'\bwine\s+"?\$\{cache\}/[^"\s]+\.exe', script, re.IGNORECASE):
        install_type = "installer_exe"

    # Extract silent installer flags if any
    silent_args = ""
    m_silent = re.search(r'\bwine\s+"?\$\{cache\}/[^"\s]+\.exe"?\s+([^\n;#]+)', joined, re.IGNORECASE)
    if m_silent:
        silent_args = m_silent.group(1).strip()

    # Extract Windows version & arch hints
    win_ver = local_vars.get("winVer", "win10")
    wine_arch = local_vars.get("WINEARCH", "win64")
    uses_sapi = ("speechsdk" in script.lower()) or ("sapi" in script.lower()) or (wine_arch == "win32")
    uses_tolk = ("tolk.dll" in script.lower()) or ("nvda" in script.lower())

    # Extract alert / gameplay notes
    notes: list[str] = []
    for m in re.finditer(r'alert\s+(?:"[^"]*"\s+"[^"]*"\s+)?"([^"]+)"', joined):
        note = m.group(1).replace("\\n", " ").strip()
        if note and note not in notes:
            notes.append(note)

    slug = re.sub(r'[^a-z0-9]+', '-', name.lower()).strip('-')
    return {
        "id": slug,
        "name": name,
        "installType": install_type,
        "downloads": downloads,
        "launcherExe": launcher_exe,
        "silentArgs": silent_args,
        "winVer": win_ver,
        "wineArch": wine_arch,
        "winetricks": verbs,
        "usesSapi": uses_sapi,
        "usesTolkOrNvda": uses_tolk,
        "notes": " ".join(notes),
    }


def main() -> None:
    if len(sys.argv) < 3:
        print("Usage: generate_agm_catalog.py <agm_repo_dir> <output_json>", file=sys.stderr)
        sys.exit(1)

    repo = Path(sys.argv[1])
    out_path = Path(sys.argv[2])
    ipfs_map = parse_ipfs_map(repo)

    ls = subprocess.run(
        ["git", "-C", str(repo), "ls-tree", "--name-only", "HEAD:.install"],
        capture_output=True,
        text=True,
        encoding="utf-8",
        check=True,
    )
    entries = []
    for filename in sorted(ls.stdout.splitlines()):
        if not filename.endswith(".sh"):
            continue
        game_name = filename[:-3]
        script = git_show(repo, f"HEAD:.install/{filename}")
        if script.startswith("#//"):
            continue
        entries.append(parse_recipe(game_name, script, ipfs_map))

    out_path.parent.mkdir(parents=True, exist_ok=True)
    payload = {
        "source": "https://git.stormux.org/storm/audiogame-manager",
        "count": len(entries),
        "games": entries,
    }
    out_path.write_text(json.dumps(payload, indent=2, ensure_ascii=False), encoding="utf-8")
    with_urls = sum(1 for e in entries if e["downloads"])
    zip_cnt = sum(1 for e in entries if e["installType"] == "zip")
    exe_cnt = sum(1 for e in entries if e["installType"] == "installer_exe")
    print(f"Generated {out_path}: {len(entries)} games ({with_urls} with URLs, {zip_cnt} zip, {exe_cnt} exe)")


if __name__ == "__main__":
    main()
