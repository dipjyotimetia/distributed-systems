#!/usr/bin/env python3
"""Structural check of the Prometheus rule files, for machines without promtool.

    python3 scripts/slo/validate-rules.py config/slo-rules.yml ...

Checks the YAML shape, that every record/alert has a non-empty expr, that alert names
and recording-rule names are valid, and that every recording rule an alert references is
defined. When the optional `promql-parser` package is installed (pip install
promql-parser) each expression is also parsed as PromQL. `promtool check rules` is the
authoritative check where it is available.
"""
import re
import sys

import yaml

NAME = re.compile(r"^[a-zA-Z_:][a-zA-Z0-9_:]*$")
REFERENCE = re.compile(r"slo:[a-zA-Z0-9_:]+")

try:
    import promql_parser
except ImportError:  # optional
    promql_parser = None


def check(path):
    errors = []
    document = yaml.safe_load(open(path))
    rules = [rule for group in document["groups"] for rule in group["rules"]]
    recorded = {rule["record"] for rule in rules if "record" in rule}
    for rule in rules:
        name = rule.get("record") or rule.get("alert")
        if not name or not NAME.match(name):
            errors.append(f"{path}: invalid rule name {name!r}")
        expr = rule.get("expr", "")
        if not expr.strip():
            errors.append(f"{path}: {name} has an empty expr")
            continue
        if promql_parser is not None:
            try:
                promql_parser.parse(expr)
            except Exception as error:  # parser raises its own error type
                errors.append(f"{path}: {name} does not parse: {error}")
        if "alert" in rule:
            for ref in REFERENCE.findall(expr):
                if ref not in recorded:
                    errors.append(f"{path}: alert expression references undefined rule {ref}")
            for label in ("severity", "slo"):
                if label not in rule.get("labels", {}):
                    errors.append(f"{path}: alert {name} lacks label {label}")
    print(f"{path}: {len(rules)} rules, parser={'promql-parser' if promql_parser else 'structure only'}")
    return errors


if __name__ == "__main__":
    problems = [e for p in sys.argv[1:] for e in check(p)]
    for problem in problems:
        print("ERROR " + problem)
    sys.exit(1 if problems else 0)
