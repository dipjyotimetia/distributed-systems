"""Offline drift check: ClickHouse analytics DDL vs the Avro contracts.

Run from the repository root (this module is stdlib only; it parses the SQL text and
does not execute it, so no ClickHouse or Kafka is needed; the sibling
test_gitops_manifests.py needs PyYAML):

    python3 -m unittest discover -s tests/analytics -v

The Kafka-engine source tables in config/clickhouse/init/020_kafka_sources.sql
are decoded with AvroConfluent, which binds columns to Avro fields by name, so a
renamed, retyped or added field in contracts/avro/*.avsc must be mirrored there.
The materialized views and reporting views are checked against the tables they
reference so a column rename cannot leave them dangling.
"""

import json
import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
AVRO_DIR = ROOT / "contracts" / "avro"
CH_DIR = ROOT / "config" / "clickhouse"
INIT_DIR = CH_DIR / "init"

# Avro schema file -> (topic, Kafka source table, fact table, materialized view)
PIPELINES = {
    "transaction-event.avsc": (
        "transaction-events",
        "kafka_transaction_events",
        "transaction_events_fact",
        "mv_transaction_events",
    ),
    "movement-lifecycle-event.avsc": (
        "movement-lifecycle-v1",
        "kafka_movement_lifecycle",
        "movement_lifecycle_fact",
        "mv_movement_lifecycle",
    ),
    "payment-event.avsc": (
        "payment-events.v1",
        "kafka_payment_events",
        "payment_events_fact",
        "mv_payment_events",
    ),
}

PRIMITIVES = {
    "string": "String",
    "int": "Int32",
    "long": "Int64",
    "double": "Float64",
    "float": "Float32",
    "boolean": "Bool",
}


# ---------------------------------------------------------------- SQL parsing


def read_sql():
    """All init statements, comments stripped, keyed by creation order."""
    statements = []
    for path in sorted(INIT_DIR.glob("*.sql")):
        text = re.sub(r"--[^\n]*", "", path.read_text())
        for stmt in text.split(";"):
            stmt = stmt.strip()
            if stmt:
                statements.append(stmt)
    return statements


def balanced(text, start):
    """Index just past the parenthesis group opening at text[start]."""
    assert text[start] == "("
    depth = 0
    for i in range(start, len(text)):
        if text[i] == "(":
            depth += 1
        elif text[i] == ")":
            depth -= 1
            if depth == 0:
                return i + 1
    raise ValueError("unbalanced parentheses")


def split_top_level(text):
    parts, depth, cur = [], 0, []
    for ch in text:
        if ch == "(":
            depth += 1
        elif ch == ")":
            depth -= 1
        if ch == "," and depth == 0:
            parts.append("".join(cur))
            cur = []
        else:
            cur.append(ch)
    if "".join(cur).strip():
        parts.append("".join(cur))
    return [p.strip() for p in parts]


def norm(type_sql):
    return re.sub(r"\s+", " ", type_sql.strip()).replace("( ", "(").replace(" )", ")")


def parse_tables():
    tables = {}
    for stmt in read_sql():
        m = re.match(r"CREATE TABLE IF NOT EXISTS analytics\.(\w+)\s*\(", stmt)
        if not m:
            continue
        open_idx = stmt.index("(", m.start())
        close_idx = balanced(stmt, open_idx)
        columns = {}
        order = []
        for col in split_top_level(stmt[open_idx + 1 : close_idx - 1]):
            cm = re.match(r"(\w+)\s+(.*)", col, re.S)
            ctype = re.split(r"\s+(?:DEFAULT|MATERIALIZED|CODEC|TTL)\b", cm.group(2))[0]
            columns[cm.group(1)] = norm(ctype)
            order.append(cm.group(1))
        rest = stmt[close_idx:]
        engine = re.search(r"ENGINE\s*=\s*(\w+)", rest).group(1)
        settings = {}
        sm = re.search(r"SETTINGS(.*)$", rest, re.S)
        if sm:
            for key, val in re.findall(r"(\w+)\s*=\s*('[^']*'|\d+)", sm.group(1)):
                settings[key] = val.strip("'")
        tables[m.group(1)] = {
            "columns": columns,
            "order": order,
            "engine": engine,
            "settings": settings,
        }
    return tables


def parse_materialized_views():
    views = {}
    for stmt in read_sql():
        m = re.match(
            r"CREATE MATERIALIZED VIEW IF NOT EXISTS analytics\.(\w+)\s+"
            r"TO analytics\.(\w+)\s+AS\s+SELECT(.*)\bFROM analytics\.(\w+)$",
            stmt,
            re.S,
        )
        if not m:
            continue
        items = split_top_level(m.group(3))
        outputs = []
        for item in items:
            am = re.search(r"\bAS\s+(\w+)$", item, re.S)
            outputs.append(am.group(1) if am else item.strip())
        views[m.group(1)] = {
            "target": m.group(2),
            "source": m.group(4),
            "outputs": outputs,
            "select": m.group(3),
        }
    return views


def parse_reporting_views():
    views = {}
    for stmt in read_sql():
        m = re.match(r"CREATE VIEW IF NOT EXISTS analytics\.(\w+)\s+AS\s+(.*)$", stmt, re.S)
        if m:
            views[m.group(1)] = m.group(2)
    return views


# --------------------------------------------------------------- Avro mapping


def avro_to_clickhouse(avro_type):
    if isinstance(avro_type, str):
        return PRIMITIVES[avro_type]
    if isinstance(avro_type, list):
        non_null = [t for t in avro_type if t != "null"]
        assert len(non_null) == 1 and "null" in avro_type, (
            f"unsupported Avro union {avro_type}: only [null, T] maps to Nullable(T)"
        )
        return f"Nullable({avro_to_clickhouse(non_null[0])})"
    if avro_type["type"] == "record":
        inner = ", ".join(f"{f['name']} {avro_to_clickhouse(f['type'])}" for f in avro_type["fields"])
        return f"Tuple({inner})"
    raise AssertionError(f"unsupported Avro type {avro_type}")


def avro_schema(name):
    return json.loads((AVRO_DIR / name).read_text())


# ---------------------------------------------------------------------- tests


class AvroContractTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.tables = parse_tables()
        cls.mvs = parse_materialized_views()
        cls.views = parse_reporting_views()

    def test_every_avro_schema_has_a_pipeline(self):
        on_disk = {p.name for p in AVRO_DIR.glob("*.avsc")}
        self.assertEqual(
            on_disk,
            set(PIPELINES),
            "a contracts/avro schema has no analytics pipeline (or the test mapping is stale)",
        )

    def test_kafka_source_columns_match_avro_fields(self):
        for avsc, (_, source, _, _) in PIPELINES.items():
            with self.subTest(schema=avsc):
                fields = avro_schema(avsc)["fields"]
                expected = {f["name"]: avro_to_clickhouse(f["type"]) for f in fields}
                self.assertIn(source, self.tables, f"missing Kafka table {source}")
                actual = self.tables[source]["columns"]
                self.assertEqual(
                    list(actual), [f["name"] for f in fields], f"{source}: column names/order differ from {avsc}"
                )
                self.assertEqual(
                    {k: norm(v) for k, v in actual.items()},
                    {k: norm(v) for k, v in expected.items()},
                    f"{source}: column types differ from {avsc}",
                )

    def test_kafka_sources_use_avro_confluent_on_the_right_topic(self):
        readme = (AVRO_DIR / "README.md").read_text()
        for avsc, (topic, source, _, _) in PIPELINES.items():
            with self.subTest(schema=avsc):
                settings = self.tables[source]["settings"]
                self.assertEqual(self.tables[source]["engine"], "Kafka")
                self.assertEqual(settings["kafka_topic_list"], topic)
                self.assertEqual(settings["kafka_format"], "AvroConfluent")
                self.assertRegex(settings["format_avro_schema_registry_url"], r"^http://redpanda:8081$")
                self.assertEqual(settings["kafka_broker_list"], "redpanda:9092")
                # the contracts README is the topic <-> schema source of truth
                self.assertRegex(readme, rf"`{re.escape(avsc)}`\s*\|\s*`{re.escape(topic)}`")

    def test_consumer_groups_are_unique(self):
        groups = [self.tables[s[1]]["settings"]["kafka_group_name"] for s in PIPELINES.values()]
        self.assertEqual(len(groups), len(set(groups)))

    def test_materialized_views_feed_fact_tables(self):
        for avsc, (_, source, fact, mv) in PIPELINES.items():
            with self.subTest(schema=avsc):
                self.assertIn(mv, self.mvs, f"missing materialized view {mv}")
                view = self.mvs[mv]
                self.assertEqual(view["source"], source)
                self.assertEqual(view["target"], fact)
                self.assertEqual(self.tables[fact]["engine"], "ReplacingMergeTree")
                # every fact column without a DEFAULT must be produced, in order
                fact_cols = [c for c in self.tables[fact]["order"] if c != "ingested_at"]
                self.assertEqual(view["outputs"], fact_cols, f"{mv} output columns differ from {fact}")

    def test_every_avro_field_is_consumed_by_its_view(self):
        for avsc, (_, source, _, mv) in PIPELINES.items():
            select = self.mvs[mv]["select"]
            for field in avro_schema(avsc)["fields"]:
                with self.subTest(schema=avsc, field=field["name"]):
                    self.assertRegex(select, rf"\b{field['name']}\b", f"{mv} drops Avro field {field['name']}")

    def test_record_fields_are_addressed_by_name(self):
        # tupleElement(money, 'x') must reference a real sub-field of the Avro record
        for avsc, (_, _, _, mv) in PIPELINES.items():
            record_fields = {
                f["name"]: {sf["name"] for sf in f["type"]["fields"]}
                for f in avro_schema(avsc)["fields"]
                if isinstance(f["type"], dict) and f["type"].get("type") == "record"
            }
            for col, sub in re.findall(r"tupleElement\((\w+),\s*'(\w+)'\)", self.mvs[mv]["select"]):
                with self.subTest(schema=avsc, column=col, sub=sub):
                    self.assertIn(sub, record_fields.get(col, set()))

    def test_reporting_views_reference_existing_columns(self):
        fact_columns = {c for f in PIPELINES.values() for c in self.tables[f[2]]["columns"]}
        keywords = {
            "select", "from", "final", "where", "group", "by", "and", "or", "is", "not", "null",
            "in", "as", "if", "then", "else", "end",
        }
        functions_free = {"count", "sum", "round", "countif", "argmax", "todate"}
        self.assertTrue(self.views, "no reporting views found")
        for name, body in self.views.items():
            with self.subTest(view=name):
                text = re.sub(r"'[^']*'", "", body)
                referenced_tables = re.findall(r"\bFROM analytics\.(\w+)", text)
                self.assertTrue(referenced_tables, f"{name} reads no table")
                for table in referenced_tables:
                    self.assertIn(table, self.tables, f"{name} reads unknown table {table}")
                aliases = set(re.findall(r"\bAS\s+(\w+)", text))
                text = re.sub(r"analytics\.\w+", "", text)
                for ident in set(re.findall(r"\b[a-z_][a-z0-9_]*\b", text)):
                    if ident in keywords or ident in aliases or ident in fact_columns:
                        continue
                    if re.search(rf"\b{ident}\s*\(", text, re.I) or ident in functions_free:
                        continue  # function call
                    self.fail(f"{name}: unknown identifier {ident!r} (not a fact column or alias)")

    def test_expected_reports_exist(self):
        for view in (
            "v_daily_movement_volume",
            "v_daily_transaction_volume",
            "v_settlement_totals",
            "v_daily_movement_rejection_rate",
            "v_payment_status_summary",
        ):
            self.assertIn(view, self.views)

    def test_init_files_are_shipped_to_kubernetes(self):
        kustomization = (CH_DIR / "kustomization.yaml").read_text()
        for path in INIT_DIR.glob("*.sql"):
            self.assertIn(f"init/{path.name}", kustomization, f"{path.name} missing from the K8s ConfigMap")

    def test_compose_overlay_mounts_the_init_dir(self):
        compose = (ROOT / "docker-compose.analytics.yml").read_text()
        self.assertIn("./config/clickhouse/init:/docker-entrypoint-initdb.d", compose)


if __name__ == "__main__":
    unittest.main()
