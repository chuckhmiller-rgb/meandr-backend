#!/usr/bin/env python3
"""Test Google's free ID-only text search as Meandr's way to find candidate places.

    /usr/bin/python3 tools/google/id_search_test.py            free searches, then up to 40 paid lookups for names
    /usr/bin/python3 tools/google/id_search_test.py --free     free searches only

Uses google.api.key from config/application.properties. Names and ratings are only printed, never saved.
"""
import json
import os
import re
import sys
import urllib.error
import urllib.request

BASE = os.environ.get("PLACES_BASE", "https://places.googleapis.com/v1")
MAX_LOOKUPS = 40          # hard limit on paid calls
SHOW_PER_LIST = 5

AREAS = {
    # name: (center lat, center lng, half-height and half-width of the box in degrees)
    "Nashville": (36.1626, -86.7815, 0.14, 0.17),
    "Cumberland Plateau": (36.05, -85.55, 0.25, 0.30),
}
SEARCHES = {
    "Nashville": ["museums", "live music venues", "historic landmarks", "parks", "tourist attractions"],
    "Cumberland Plateau": ["waterfalls", "state parks", "scenic overlooks", "tourist attractions"],
}
FAMOUS = {
    "Nashville": ["Country Music Hall of Fame and Museum", "Grand Ole Opry House", "Ryman Auditorium", "The Parthenon Nashville",
                  "Johnny Cash Museum", "Tennessee State Museum", "Frist Art Museum", "Cheekwood Estate & Gardens",
                  "National Museum of African American Music", "Centennial Park Nashville", "Fort Negley Visitors Center"],
    "Cumberland Plateau": ["Burgess Falls State Park", "Cummins Falls State Park", "Rock Island State Park Tennessee",
                           "Edgar Evins State Park", "Fall Creek Falls State Park"],
}


def api_key():
    path = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..", "config", "application.properties")
    with open(path, encoding="utf-8") as f:
        found = re.search(r"^google\.api\.key=(\S+)", f.read(), re.M)
    if not found:
        sys.exit("google.api.key is blank in config/application.properties")
    return found.group(1)


KEY = api_key()


def call(path, fields, body=None):
    request = urllib.request.Request(
        BASE + path,
        data=json.dumps(body).encode() if body else None,
        headers={"Content-Type": "application/json", "X-Goog-Api-Key": KEY, "X-Goog-FieldMask": fields},
    )
    try:
        with urllib.request.urlopen(request, timeout=20) as response:
            return json.load(response)
    except urllib.error.HTTPError as e:
        try:
            message = json.load(e)["error"]["message"]
        except Exception:
            message = e.reason
        sys.exit(f"Google refused the request ({e.code}): {message}".replace(KEY, "[key]"))
    except urllib.error.URLError as e:
        sys.exit(f"Could not reach Google: {e.reason}")


def ids(text, area):
    """Free: asks for nothing but place IDs."""
    lat, lng, dy, dx = AREAS[area]
    body = {"textQuery": text, "pageSize": 20, "locationRestriction": {"rectangle": {
        "low": {"latitude": lat - dy, "longitude": lng - dx}, "high": {"latitude": lat + dy, "longitude": lng + dx}}}}
    return [p["id"] for p in call("/places:searchText", "places.id", body).get("places", [])]


def main():
    lists = {}
    print("== Is the order steady? Each search runs twice ==")
    for area, texts in SEARCHES.items():
        for text in texts:
            first, second = ids(text, area), ids(text, area)
            lists[area, text] = first
            print(f"  {area:19} {text:20} {len(first):2} results, {len(set(first[:10]) & set(second[:10]))} of the top 10 the same")

    print("\n== Where the well-known places come (best position in any list) ==")
    for area, names in FAMOUS.items():
        for name in names:
            found = ids(name, area)
            if not found:
                print(f"  {name:43} not in this area")
                continue
            spots = sorted((lst.index(found[0]) + 1, text) for (a, text), lst in lists.items() if a == area and found[0] in lst)
            print(f"  {name:43} " + ("; ".join(f"#{n} in {t}" for n, t in spots) or "NOT IN ANY LIST"))

    if "--free" in sys.argv:
        return
    print(f"\n== Top {SHOW_PER_LIST} of each list (paid lookups, {MAX_LOOKUPS} at most) ==")
    seen = {}
    for (area, text), found in lists.items():
        print(f"  {area} / {text}")
        for n, pid in enumerate(found[:SHOW_PER_LIST], 1):
            if pid not in seen:
                if len(seen) >= MAX_LOOKUPS:
                    print("     (lookup limit reached)")
                    break
                seen[pid] = call(f"/places/{pid}", "displayName,rating,userRatingCount,primaryType")
            p = seen[pid]
            print(f"     {n}. {p.get('displayName', {}).get('text', '?')[:44]:44} {p.get('rating', 0):.1f} "
                  f"{p.get('userRatingCount', 0):>7,} reviews  {p.get('primaryType', '')}")
    print(f"\nPaid lookups used: {len(seen)}")


if __name__ == "__main__":
    main()
