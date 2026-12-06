#!/usr/bin/env python3
"""Check that every contracts/avro/*.avsc is BACKWARD compatible with its base-branch version.

BACKWARD (the Schema Registry default we set per subject) means a consumer using the new
schema can read records written with the old one. A schema that is new on this branch has
nothing to compare against and passes.

Usage: check-avro-compat.py <base-git-ref>
Run with the pinned Avro library, e.g.:
  uv run --no-project --with avro==1.12.1 python scripts/check-avro-compat.py origin/main
"""
from __future__ import annotations

import subprocess
import sys
from pathlib import Path

import avro.schema
from avro.compatibility import ReaderWriterCompatibilityChecker, SchemaCompatibilityType

ROOT = Path(__file__).resolve().parent.parent
AVRO_DIR = "contracts/avro"


def base_text(ref: str, path: str) -> str | None:
    result = subprocess.run(["git", "show", f"{ref}:{path}"], cwd=ROOT, capture_output=True, text=True)
    return result.stdout if result.returncode == 0 else None


def main() -> int:
    if len(sys.argv) != 2:
        print(__doc__, file=sys.stderr)
        return 2
    ref = sys.argv[1]
    checker = ReaderWriterCompatibilityChecker()
    failures = 0
    for current in sorted((ROOT / AVRO_DIR).glob("*.avsc")):
        rel = current.relative_to(ROOT).as_posix()
        old = base_text(ref, rel)
        if old is None:
            print(f"new      {rel} (no base version)")
            continue
        reader = avro.schema.parse(current.read_text())
        writer = avro.schema.parse(old)
        result = checker.get_compatibility(reader, writer)
        if result.compatibility is SchemaCompatibilityType.compatible:
            print(f"ok       {rel}")
            continue
        failures += 1
        print(f"BREAKING {rel}: new schema cannot read data written with {ref}")
        for message, location in zip(result.messages, result.locations):
            print(f"  - {message} (at {location})")
    if failures:
        print(f"{failures} Avro schema(s) are not BACKWARD compatible with {ref}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
