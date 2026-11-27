#!/usr/bin/env python3
"""
Generates app/src/main/assets/voxdeck/blind-accessible-seed.json from
https://github.com/ChristendomStrategist/blind-accessible-games-list (README.md + data/games.json).
"""
import json
import os
import re
import urllib.request

README_URL = "https://raw.githubusercontent.com/ChristendomStrategist/blind-accessible-games-list/main/README.md"
GAMES_JSON_URL = "https://raw.githubusercontent.com/ChristendomStrategist/blind-accessible-games-list/main/data/games.json"

LINK_RE = re.compile(r"\[([^\]]+)\]\((https?://[^)\s]+)\)")
STEAM_APP_RE = re.compile(r"store\.steampowered\.com/app/(\d+)")
GITHUB_REPO_RE = re.compile(r"github\.com/([A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+)")


def fetch(url: str) -> str:
    req = urllib.request.Request(url, headers={"User-Agent": "VoxDeck-Catalog-Builder/0.1"})
    return urllib.request.urlopen(req, timeout=20).read().decode("utf-8", "replace")


def parse_readme(md: str):
    entries = []
    section = "games"
    for raw_line in md.splitlines():
        line = raw_line.strip()
        if line.startswith("#"):
            low = line.lower()
            if "accidentally accessible" in low:
                section = "accidental"
            elif "ios games" in low:
                section = "ios"
            elif low == "## games":
                section = "games"
            elif "donate" in low:
                section = "other"
            continue
        if section not in ("games", "accidental"):
            continue
        if not line.startswith("- "):
            continue

        links = LINK_RE.findall(line)
        if not links:
            continue

        first_label, first_url = links[0]
        name = first_label.strip().rstrip(",")
        if not name:
            continue

        steam_app_id = None
        store_url = first_url
        mod_name = ""
        mod_url = ""
        github_repo = ""

        for label, url in links:
            m_steam = STEAM_APP_RE.search(url)
            if m_steam and steam_app_id is None:
                steam_app_id = int(m_steam.group(1))
                store_url = url
                continue
            if url != first_url and not mod_url:
                mod_name = label.strip().rstrip(",")
                mod_url = url
            m_gh = GITHUB_REPO_RE.search(url)
            if m_gh and not github_repo:
                github_repo = m_gh.group(1).rstrip("/")

        # Extract plain-text accessibility description after the last " - "
        plain = LINK_RE.sub(r"\1", line[2:])
        desc = ""
        if " - " in plain:
            desc = plain.split(" - ", 1)[1].strip()
        else:
            desc = plain.strip()

        low_desc = desc.lower()
        if "fully accessible" in low_desc:
            level = "Fully accessible"
        elif "mostly accessible" in low_desc:
            level = "Mostly accessible"
        elif "work in progress" in low_desc:
            level = "Work in progress"
        elif section == "accidental":
            level = "Accidentally accessible"
        else:
            level = "Accessible"

        entries.append({
            "name": name,
            "steamAppId": steam_app_id,
            "section": section,
            "accessibilityLevel": level,
            "storeUrl": store_url,
            "modName": mod_name,
            "modUrl": mod_url,
            "githubRepo": github_repo,
            "notes": desc,
        })

    return entries


def main():
    readme = fetch(README_URL)
    updated = ""
    try:
        gj = json.loads(fetch(GAMES_JSON_URL))
        updated = gj.get("updated", "")
    except Exception:
        pass

    entries = parse_readme(readme)
    out = {
        "source": "https://github.com/ChristendomStrategist/blind-accessible-games-list",
        "updated": updated,
        "count": len(entries),
        "games": entries,
    }
    root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    dest = os.path.join(root, "app", "src", "main", "assets", "voxdeck", "blind-accessible-seed.json")
    os.makedirs(os.path.dirname(dest), exist_ok=True)
    with open(dest, "w", encoding="utf-8") as f:
        json.dump(out, f, indent=2, ensure_ascii=False)
    steam_cnt = sum(1 for e in entries if e["steamAppId"] is not None)
    gh_cnt = sum(1 for e in entries if e["githubRepo"])
    print(f"Wrote {len(entries)} entries ({steam_cnt} with Steam AppID, {gh_cnt} with GitHub mod repo) to {dest}")


if __name__ == "__main__":
    main()
