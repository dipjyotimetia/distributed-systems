#!/usr/bin/env python3
"""Checks the PII/PCI scrubbing processors in both OpenTelemetry Collector configs.

* the Compose and Kubernetes configs carry identical attributes/redaction/transform blocks;
* every pipeline that exports telemetry runs them;
* the regexes mask emails, card PANs, phone numbers, JWTs and bearer tokens, SQL literals
  and secret URL parameters, and leave ordinary identifiers (epoch millis, UUIDs) alone.

This is NOT a collector config validation: it does not start the collector or check that
the processor options are accepted. The collector uses RE2; the patterns here only use syntax
that Python's `re` shares, so their semantics are exercised with `re`. Validating the config
itself needs `otelcol-contrib validate --config ...`, which is not run in CI here.
Run: python3 scripts/ci/test_otel_redaction.py
"""
import re
import sys
import unittest
from pathlib import Path

import yaml

ROOT = Path(__file__).resolve().parents[2]
PII = ("attributes/pii", "redaction/pii", "transform/pii")


def compose_config():
    return yaml.safe_load((ROOT / "config/otel-collector.yaml").read_text())


def kubernetes_config():
    for doc in yaml.safe_load_all((ROOT / "kubernetes/observability/otel-collector.yaml").read_text()):
        if doc and doc.get("kind") == "ConfigMap":
            return yaml.safe_load(doc["data"]["otel-collector-config.yaml"])
    raise AssertionError("collector ConfigMap not found")


def ottl_replacements(statements):
    """Parse `replace_pattern(target, "regex", "replacement")` OTTL statements."""
    out = []
    quoted = r'"((?:\\.|[^"\\])*)"'
    for statement in statements:
        m = re.match(r"replace_pattern\((.+?), " + quoted + ", " + quoted + r"\)", statement)
        assert m, statement
        target, regex, replacement = m.groups()
        regex = regex.replace("\\\\", "\\")
        replacement = re.sub(r"\$\$(\d)", r"\\\1", replacement)
        out.append((target, re.compile(regex), replacement))
    return out


class RedactionConfig(unittest.TestCase):
    def test_both_configs_share_the_same_blocks(self):
        compose, kube = compose_config(), kubernetes_config()
        for name in PII:
            self.assertEqual(compose["processors"][name], kube["processors"][name], name)

    def test_every_exporting_pipeline_scrubs_before_export(self):
        for config in (compose_config(), kubernetes_config()):
            for name, pipeline in config["service"]["pipelines"].items():
                processors = pipeline["processors"]
                for processor in PII:
                    self.assertIn(processor, processors, f"{name} pipeline")
                self.assertLess(processors.index("transform/pii"), processors.index("batch"))

    def test_authorization_headers_are_deleted(self):
        actions = {a["key"]: a["action"] for a in compose_config()["processors"]["attributes/pii"]["actions"]}
        for key in ("http.request.header.authorization", "http.request.header.cookie", "authorization"):
            self.assertEqual(actions[key], "delete")


class Patterns(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        redaction = compose_config()["processors"]["redaction/pii"]
        cls.values = [re.compile(p) for p in redaction["blocked_values"]]
        cls.keys = [re.compile(p) for p in redaction["blocked_key_patterns"]]
        transform = compose_config()["processors"]["transform/pii"]
        cls.trace = ottl_replacements(s.split(" where ")[0] for s in transform["trace_statements"][0]["statements"])
        cls.logs = ottl_replacements(s.split(" where ")[0] for s in transform["log_statements"][0]["statements"])

    def masked(self, text):
        return any(p.search(text) for p in self.values)

    def test_values_that_must_be_masked(self):
        for sample in [
            "alice@example.com",
            "contact bob.smith+tag@mail.example.co.uk now",
            "card 4111 1111 1111 1111 declined",
            "pan=5500-0000-0000-0004",
            "4111111111111111",
            "amex 3782 822463 10005",
            "call +61 412 345 678",
            "+14155550123",
            "(415) 555-0123",
            "415-555-0123",
            "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjMifQ.c2lnbmF0dXJlMTIz",
            "Authorization: Bearer abcdef0123456789.token",
        ]:
            self.assertTrue(self.masked(sample), sample)

    def test_ordinary_values_are_left_alone(self):
        for sample in [
            "1700000000000",  # epoch millis
            "0af7651916cd43dd8448eb211c80319c",  # trace id
            "550e8400-e29b-41d4-a716-446655440000",  # uuid
            "GET /api/v1/accounts/42",
            "transactions_service.event_outbox",
            "12345",
        ]:
            self.assertFalse(self.masked(sample), sample)

    def test_sensitive_attribute_keys_are_blocked(self):
        for key in ["password", "card.number", "user.email", "account_number",
                    "customer.phone", "db.query.parameter.1", "cvv", "payment.iban", "api-key", "refresh_token"]:
            self.assertTrue(any(p.search(key) for p in self.keys), key)
        for key in ["http.method", "db.system", "account.id", "span.kind", "net.peer.name", "http.status_code"]:
            self.assertFalse(any(p.search(key) for p in self.keys), key)

    def sub(self, rules, target, text):
        for t, regex, replacement in rules:
            if t == target:
                text = regex.sub(replacement, text)
        return text

    def test_sql_literals_are_dropped(self):
        sql = "SELECT * FROM users WHERE email = 'a@b.com' AND name = 'O''Brien' AND acct = 123456789"
        for target in ('attributes["db.statement"]', 'attributes["db.query.text"]'):
            out = self.sub(self.trace, target, sql)
            self.assertEqual(out, "SELECT * FROM users WHERE email = ? AND name = ? AND acct = ?")
        placeholders = "UPDATE a SET x = ? WHERE id = $1 LIMIT 10"
        self.assertEqual(self.sub(self.trace, 'attributes["db.statement"]', placeholders), placeholders)

    def test_secret_url_parameters_are_masked(self):
        out = self.sub(self.trace, 'attributes["url.full"]', "https://x/y?a=1&token=abc123&b=2")
        self.assertEqual(out, "https://x/y?a=1&token=[REDACTED]&b=2")
        out = self.sub(self.trace, 'attributes["url.query"]', "password=hunter2&a=1")
        self.assertEqual(out, "password=[REDACTED]&a=1")

    def test_log_bodies_are_masked(self):
        body = "user a@b.com paid with 4111 1111 1111 1111 using Bearer abcdefgh12345678 jwt eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjMifQ.c2lnbmF0dXJlMTIz"
        out = self.sub(self.logs, "body", body)
        for leaked in ("a@b.com", "4111", "abcdefgh12345678", "eyJhbGci"):
            self.assertNotIn(leaked, out)
        self.assertIn("[REDACTED_EMAIL]", out)
        self.assertIn("[REDACTED_PAN]", out)


if __name__ == "__main__":
    sys.exit(unittest.main(verbosity=1))
