#!/usr/bin/env python3
"""Check that the External Secrets overlays source every Secret the workloads read.

For each overlay that uses kubernetes/components/external-secrets, render it with
`kubectl kustomize` and fail when a workload reads a Secret key (env secretKeyRef,
envFrom secretRef or a secret volume) that no ExternalSecret provides, unless the
Secret is in DEV_FIXTURES (deliberately committed dummy values) or OUT_OF_BAND
(created by an operator, documented in kubernetes/README.md). Also fails when an
ExternalSecret-backed Secret is still rendered as a plain Secret.

Usage: scripts/check-external-secrets.py [overlay ...]
"""
import subprocess
import sys

import yaml

OVERLAYS = ["kubernetes/overlays/external-secrets", "kubernetes/overlays/payments-sftp-external-secrets"]

# Committed dummy values that are not real credentials (see docs/security-architecture.md).
DEV_FIXTURES = {"banking-thirdparty-keys", "ai-api-key", "banking-sim-secret"}
# Provisioned by the operator before applying the overlay (kubernetes/README.md).
OUT_OF_BAND = {"banking-workflow-credentials"}


class _AnyKey(set):
    def __contains__(self, item):
        return True


ANY_KEY = _AnyKey()


def refs(node, found):
    if isinstance(node, dict):
        key_ref = node.get("secretKeyRef")
        if isinstance(key_ref, dict) and "name" in key_ref:
            found.setdefault(key_ref["name"], set()).add(key_ref.get("key"))
        env_from = node.get("secretRef")
        if isinstance(env_from, dict) and "name" in env_from:
            found.setdefault(env_from["name"], set()).add(None)
        volume = node.get("secret")
        if isinstance(volume, dict) and "secretName" in volume:
            keys = found.setdefault(volume["secretName"], set())
            items = volume.get("items") or []
            keys.update(item["key"] for item in items) if items else keys.add(None)
        for value in node.values():
            refs(value, found)
    elif isinstance(node, list):
        for value in node:
            refs(value, found)


def check(overlay):
    rendered = subprocess.run(["kubectl", "kustomize", overlay], check=True, capture_output=True, text=True).stdout
    docs = [doc for doc in yaml.safe_load_all(rendered) if doc]
    external = {}
    plain = set()
    used = {}
    for doc in docs:
        kind = doc.get("kind")
        if kind == "ExternalSecret":
            target = doc["spec"]["target"]["name"]
            # dataFrom.extract copies every property at the Vault path, so any key may exist.
            external[target] = ANY_KEY if doc["spec"].get("dataFrom") else \
                {item["secretKey"] for item in doc["spec"].get("data", [])}
        elif kind == "Secret":
            plain.add(doc["metadata"]["name"])
        else:
            refs(doc, used)
    errors = []
    for name in sorted(plain & set(external)):
        errors.append(f"{name}: rendered both as a plain Secret and an ExternalSecret")
    for name, keys in sorted(used.items()):
        if name in DEV_FIXTURES or name in OUT_OF_BAND:
            continue
        if name not in external:
            errors.append(f"{name}: read by a workload but not provided by an ExternalSecret")
            continue
        missing = sorted(key for key in keys if key is not None and key not in external[name])
        if missing:
            errors.append(f"{name}: keys {missing} read by a workload but missing from the ExternalSecret")
    for name in sorted(plain - DEV_FIXTURES):
        if name in used:
            errors.append(f"{name}: plain Secret with real credentials left in an External Secrets overlay")
    return errors


def main():
    failed = False
    for overlay in sys.argv[1:] or OVERLAYS:
        errors = check(overlay)
        for error in errors:
            print(f"FAIL {overlay}: {error}")
        if not errors:
            print(f"ok   {overlay}")
        failed |= bool(errors)
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    main()
