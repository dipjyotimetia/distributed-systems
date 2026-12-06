#!/usr/bin/env python3
"""Gate 4: every WireMock stub was used and every outbound request matched a stub.

Reads the WireMock admin API after the suite has run:
  - GET /__admin/requests/unmatched  -> any entry fails the gate (the service called a
    dependency the fixtures do not describe).
  - GET /__admin/mappings + /__admin/requests -> a mapping no request hit fails the gate
    (an orphan fixture that no test consumes).

Some services call their dependencies asynchronously after answering (account balance
enrichment, user-service identity checks), so unused stubs are polled for up to --wait
seconds before failing. Stdlib only.
"""
from __future__ import annotations

import argparse
import json
import sys
import time
import urllib.request


def get(base: str, path: str) -> dict:
    with urllib.request.urlopen(f"{base}{path}", timeout=10) as response:
        return json.load(response)


def describe(mapping: dict) -> str:
    request = mapping.get("request", {})
    url = next((request[key] for key in ("url", "urlPath", "urlPattern", "urlPathPattern") if key in request), "?")
    name = mapping.get("name") or mapping.get("id")
    return f"{request.get('method', 'ANY')} {url} ({name})"


def unused_mappings(base: str) -> list[dict]:
    mappings = get(base, "/__admin/mappings").get("mappings", [])
    hit = set()
    for entry in get(base, "/__admin/requests").get("requests", []):
        stub = entry.get("stubMapping") or {}
        if entry.get("wasMatched", True) and stub.get("id"):
            hit.add(stub["id"])
    return [mapping for mapping in mappings if mapping.get("id") not in hit]


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--wiremock", required=True, help="WireMock base URL, e.g. http://127.0.0.1:18080")
    parser.add_argument("--wait", type=float, default=15.0, help="seconds to wait for async calls")
    args = parser.parse_args()
    base = args.wiremock.rstrip("/")

    deadline = time.monotonic() + args.wait
    unused = unused_mappings(base)
    while unused and time.monotonic() < deadline:
        time.sleep(1)
        unused = unused_mappings(base)

    unmatched = get(base, "/__admin/requests/unmatched").get("requests", [])
    failed = False
    if unmatched:
        failed = True
        print(f"FAIL: {len(unmatched)} outbound request(s) matched no stub:")
        for request in unmatched:
            print(f"  - {request.get('method')} {request.get('url')}")
    if unused:
        failed = True
        print(f"FAIL: {len(unused)} stub(s) were never hit by the suite (consume or delete them):")
        for mapping in unused:
            print(f"  - {describe(mapping)}")
    if not failed:
        print("OK: every stub was hit and every outbound request matched a stub")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
