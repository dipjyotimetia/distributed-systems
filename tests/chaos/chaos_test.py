#!/usr/bin/env python3
"""Fault-injection test for the Compose stack (docker-compose.chaos.yml).

Toxiproxy sits between transactions-service and Postgres, Redpanda and
fraud-service, and between the gateway and transactions-service. Each scenario
injects a fault, drives transfers through the gateway with Idempotency-Keys, removes
the fault, retries every key, and then asserts invariants against Postgres:

  * a transfer the gateway acknowledged (201) is durable
  * no key is applied twice and every posting set is balanced (two legs, sum zero)
  * the customer's total balance is conserved, and each balance equals its last
    posting's balance_after
  * the transactional outbox eventually drains after a broker outage
  * fraud outage follows FRAUD_FAIL_OPEN (open: transfer accepted, closed: rejected)
  * gateway failures are RFC 9457 problem+json with status 503 or 504

Run through `make chaos-compose` (starts and stops the stack) or directly against a
running chaos stack: `python3 tests/chaos/chaos_test.py`.

Environment: GATEWAY_URL (http://localhost:8080), TOXIPROXY_URL (http://localhost:8474),
TRANSACTIONS_METRICS_URL (http://localhost:8083/actuator/prometheus), FRAUD_FAIL_OPEN
(true; must match what the stack was started with), COMPOSE_FILES
("docker-compose.yml docker-compose.chaos.yml").
"""
import json
import os
import re
import subprocess
import sys
import time
import urllib.error
import urllib.request
import uuid
from concurrent.futures import ThreadPoolExecutor

GATEWAY = os.environ.get("GATEWAY_URL", "http://localhost:8080").rstrip("/")
TOXIPROXY = os.environ.get("TOXIPROXY_URL", "http://localhost:8474").rstrip("/")
METRICS = os.environ.get("TRANSACTIONS_METRICS_URL", "http://localhost:8083/actuator/prometheus")
FAIL_OPEN = os.environ.get("FRAUD_FAIL_OPEN", "true").lower() != "false"
COMPOSE_FILES = os.environ.get("COMPOSE_FILES", "docker-compose.yml docker-compose.chaos.yml").split()
PASSWORD = "ChaosTest123!"
INITIAL_BALANCE = 500
# Access tokens last 15 minutes behind the gateway; refresh well before that.
TOKEN_REFRESH_SECONDS = 540
OUTBOX_DRAIN_SECONDS = int(os.environ.get("OUTBOX_DRAIN_SECONDS", "120"))
PROBLEM_CODES = {"UPSTREAM_TIMEOUT", "UPSTREAM_UNAVAILABLE"}

failures = []


def check(condition, message):
    print(("  ok   " if condition else "  FAIL ") + message, flush=True)
    if not condition:
        failures.append(message)
    return condition


# ----------------------------------------------------------------------------- HTTP

def http(method, url, body=None, headers=None, timeout=20):
    data = json.dumps(body).encode() if body is not None else None
    request = urllib.request.Request(url, data=data, method=method)
    request.add_header("Content-Type", "application/json")
    for name, value in (headers or {}).items():
        request.add_header(name, value)
    try:
        with urllib.request.urlopen(request, timeout=timeout) as response:
            return response.status, response.headers.get("Content-Type", ""), response.read()
    except urllib.error.HTTPError as error:
        return error.code, error.headers.get("Content-Type", ""), error.read()
    except (urllib.error.URLError, TimeoutError, ConnectionError) as error:
        return 0, "", str(error).encode()


def parse(body):
    try:
        return json.loads(body)
    except (ValueError, TypeError):
        return None


# ------------------------------------------------------------------------ Toxiproxy

def toxi(method, path, body=None):
    status, _, payload = http(method, TOXIPROXY + path, body)
    if status >= 300:
        raise RuntimeError(f"toxiproxy {method} {path} -> {status} {payload!r}")
    return parse(payload)


def add_latency(proxy, millis, jitter=0):
    toxi("POST", f"/proxies/{proxy}/toxics", {
        "name": f"latency-{proxy}", "type": "latency", "stream": "downstream",
        "toxicity": 1.0, "attributes": {"latency": millis, "jitter": jitter},
    })


def set_enabled(proxy, enabled):
    toxi("POST", f"/proxies/{proxy}", {"enabled": enabled})


def heal():
    toxi("POST", "/reset")


# ---------------------------------------------------------------------------- Postgres

def compose(*args):
    return subprocess.run(["docker", "compose"] + [x for f in COMPOSE_FILES for x in ("-f", f)] + list(args),
                          check=True, capture_output=True, text=True).stdout


def sql(query):
    out = compose("exec", "-T", "postgres", "psql", "-U", "postgres", "-d", "banking_app", "-At", "-c", query)
    return out.strip()


def sql_int(query):
    return int(sql(query) or 0)


# ------------------------------------------------------------------------ test actor

class Customer:
    def __init__(self):
        self.name = "chaos" + uuid.uuid4().hex[:10]
        status, _, body = http("POST", GATEWAY + "/api/v1/users/register",
                               {"username": self.name, "email": f"{self.name}@chaos.example.test",
                                "password": PASSWORD})
        assert status == 201, f"register returned {status}: {body!r}"
        self.user_id = parse(body)["id"]
        self.login()
        self.accounts = []
        for kind in ("CHECKING", "SAVINGS"):
            status, _, body = http("POST", GATEWAY + "/api/v1/accounts",
                                   {"accountType": kind, "initialBalance": INITIAL_BALANCE}, self.headers)
            assert status == 201, f"create account returned {status}: {body!r}"
            self.accounts.append(parse(body)["id"])
        self.sent = {}       # key -> (from, to)
        self.accepted = set()  # keys that got a 201 at some point

    def login(self):
        """(Re)authenticate: access tokens are short lived and a run can outlast one."""
        status, body = 0, b""
        for attempt in range(10):
            status, _, body = http("POST", GATEWAY + "/api/v1/users/login",
                                   {"usernameOrEmail": self.name, "password": PASSWORD})
            if status == 200:
                self.headers = {"Authorization": "Bearer " + parse(body)["token"]}
                self.token_at = time.time()
                return
            time.sleep(1 + attempt)  # 429 from the gateway's auth rate limit, or a restart
        raise AssertionError(f"login returned {status}: {body!r}")

    @property
    def account_list(self):
        return ",".join(str(a) for a in self.accounts)

    def transfer(self, key, direction=0, timeout=20):
        source, target = (self.accounts[0], self.accounts[1]) if direction % 2 == 0 else (self.accounts[1], self.accounts[0])
        self.sent.setdefault(key, (source, target))
        source, target = self.sent[key]
        for attempt in range(2):
            if time.time() - self.token_at > TOKEN_REFRESH_SECONDS:
                self.login()
            status, ctype, body = http(
                "POST", GATEWAY + "/api/v1/transactions/transfer",
                {"fromAccountId": source, "toAccountId": target, "amount": 1, "description": "chaos"},
                dict(self.headers, **{"Idempotency-Key": key}), timeout)
            if status == 401 and attempt == 0:
                self.login()
                continue
            break
        if status == 201:
            self.accepted.add(key)
        return status, ctype, body

    def burst(self, count, threads=4):
        keys = [f"chaos-{uuid.uuid4().hex}" for _ in range(count)]
        with ThreadPoolExecutor(threads) as pool:
            results = list(pool.map(lambda item: (item[1], self.transfer(item[1], item[0])), enumerate(keys)))
        return results

    def retry_until_applied(self, deadline_seconds=90):
        """Client behaviour after an outage: resend every unacknowledged key unchanged."""
        deadline = time.time() + deadline_seconds
        pending = [k for k in self.sent if k not in self.accepted]
        while pending and time.time() < deadline:
            for key in list(pending):
                status, _, _ = self.transfer(key)
                if status == 201:
                    pending.remove(key)
            if pending:
                time.sleep(2)
        return pending

    def invariants(self, label, expect_unaccepted=()):
        a = self.account_list
        print(f" invariants after {label}")
        completed = sql_int(
            f"SELECT count(*) FROM transactions_service.transactions WHERE user_id={self.user_id} "
            "AND type='TRANSFER' AND status='COMPLETED'")
        check(completed >= len(self.accepted),
              f"every acknowledged transfer is durable ({completed} completed >= {len(self.accepted)} acknowledged)")
        check(completed <= len(self.sent), f"no key applied twice ({completed} completed <= {len(self.sent)} keys)")
        duplicate_keys = sql_int(
            "SELECT count(*) FROM (SELECT idempotency_key FROM transactions_service.transactions "
            f"WHERE user_id={self.user_id} AND idempotency_key IS NOT NULL GROUP BY 1 HAVING count(*) > 1) d")
        check(duplicate_keys == 0, "one transaction row per Idempotency-Key")
        duplicate_postings = sql_int(
            "SELECT count(*) FROM (SELECT account_id, operation_id FROM accounts_service.account_postings "
            f"WHERE account_id IN ({a}) GROUP BY 1, 2 HAVING count(*) > 1) d")
        check(duplicate_postings == 0, "no duplicate ledger posting per (account, operation)")
        unbalanced = sql_int(
            "SELECT count(*) FROM (SELECT operation_id FROM accounts_service.account_postings "
            f"WHERE account_id IN ({a}) AND source NOT IN ('OPENING', 'MANUAL_ADJUSTMENT') "
            "GROUP BY operation_id HAVING count(*) <> 2 OR sum(amount) <> 0) d")
        # OPENING and MANUAL_ADJUSTMENT postings are single-leg by design (AccountService
        # via MovementReservations.recordPosting); every other operation for this customer
        # is a transfer with a debit and a credit leg.
        check(unbalanced == 0, "every transfer operation has two legs that sum to zero")
        total = sql(f"SELECT sum(balance) FROM accounts_service.accounts WHERE id IN ({a})")
        check(float(total) == float(INITIAL_BALANCE * 2), f"customer total balance conserved ({total})")
        stale = sql_int(
            "SELECT count(*) FROM accounts_service.accounts a JOIN LATERAL ("
            "SELECT balance_after FROM accounts_service.account_postings p "
            "WHERE p.account_id = a.id ORDER BY p.id DESC LIMIT 1) l ON true "
            f"WHERE a.id IN ({a}) AND a.balance <> l.balance_after")
        check(stale == 0, "each balance equals its last posting's balance_after")
        for key in expect_unaccepted:
            applied = sql_int(
                "SELECT count(*) FROM transactions_service.transactions "
                f"WHERE user_id={self.user_id} AND idempotency_key='{key}' AND status='COMPLETED'")
            check(applied == 0, f"rejected key {key[:18]} left no completed transaction")

    def _outbox_count(self, condition):
        # Transaction events reference transaction_id; movement lifecycle events have a NULL
        # transaction_id and reference movement_id (customer_movements) instead.
        return sql_int(
            "SELECT count(*) FROM transactions_service.event_outbox o "
            "LEFT JOIN transactions_service.transactions t ON t.id = o.transaction_id "
            "LEFT JOIN transactions_service.customer_movements m ON m.id = o.movement_id "
            f"WHERE COALESCE(t.user_id, m.user_id) = {self.user_id} AND {condition}")

    def outbox_open(self):
        return self._outbox_count("o.published_at IS NULL AND o.failed_at IS NULL")

    def outbox_quarantined(self):
        return self._outbox_count("o.failed_at IS NOT NULL")


def is_problem(status, ctype, body):
    payload = parse(body) or {}
    return (status in (503, 504) and ctype.startswith("application/problem+json")
            and payload.get("status") == status and payload.get("code") in PROBLEM_CODES)


def wait_healthy(customer, seconds=90):
    """A transfer round trip succeeds again (breakers closed, pools recovered)."""
    deadline = time.time() + seconds
    while time.time() < deadline:
        if customer.transfer(f"chaos-canary-{uuid.uuid4().hex}")[0] == 201:
            return True
        time.sleep(2)
    return False


def outbox_oldest_seconds():
    status, _, body = http("GET", METRICS, timeout=5)
    if status != 200:
        return None
    match = re.search(r"^transactions_outbox_oldest_seconds(?:\{[^}]*\})?\s+([0-9.eE+-]+)$", body.decode(), re.M)
    return float(match.group(1)) if match else None


# ------------------------------------------------------------------------- scenarios

def scenario_gateway_upstream_latency(c):
    print("\n[1] gateway -> transactions-service latency beyond the gateway timeout")
    add_latency("transactions-upstream", 6000)
    results = c.burst(6, threads=2)
    heal()
    statuses = [r[1][0] for r in results]
    check(all(is_problem(*r[1]) for r in results), f"every failure is 503/504 problem+json (statuses {sorted(statuses)})")
    check(504 in statuses, "a slow upstream surfaces as 504 UPSTREAM_TIMEOUT")
    time.sleep(12)  # circuit breaker wait-duration-in-open-state is 10 s
    check(wait_healthy(c), "transfers recover after the latency is removed")
    check(not c.retry_until_applied(), "every key is applied by a plain retry")
    c.invariants("gateway latency")


def scenario_gateway_upstream_outage(c):
    print("\n[2] gateway -> transactions-service unreachable")
    set_enabled("transactions-upstream", False)
    results = c.burst(6, threads=2)
    set_enabled("transactions-upstream", True)
    statuses = [r[1][0] for r in results]
    check(all(is_problem(*r[1]) for r in results), f"every failure is 503/504 problem+json (statuses {sorted(statuses)})")
    time.sleep(12)
    check(wait_healthy(c), "transfers recover after the upstream returns")
    check(not c.retry_until_applied(), "every key is applied by a plain retry")
    c.invariants("gateway outage")


def scenario_postgres_latency(c):
    print("\n[3] transactions-service -> Postgres latency")
    add_latency("postgres", 1500, jitter=500)
    results = c.burst(8, threads=4)
    heal()
    statuses = sorted(r[1][0] for r in results)
    check(all(s in (201, 500, 503, 504) for s in statuses), f"only success or server-side failures (statuses {statuses})")
    check(all(is_problem(*r[1]) for r in results if r[1][0] in (503, 504)), "gateway-generated failures are problem+json")
    time.sleep(12)
    check(wait_healthy(c), "transfers recover after the latency is removed")
    check(not c.retry_until_applied(), "every key is applied by a plain retry")
    c.invariants("postgres latency")


def scenario_postgres_outage(c):
    print("\n[4] transactions-service -> Postgres outage")
    set_enabled("postgres", False)
    results = c.burst(6, threads=3)
    set_enabled("postgres", True)
    statuses = sorted(r[1][0] for r in results)
    check(all(s in (500, 503, 504) for s in statuses), f"no transfer is acknowledged without a database (statuses {statuses})")
    check(all(is_problem(*r[1]) for r in results if r[1][0] in (503, 504)), "gateway-generated failures are problem+json")
    time.sleep(12)
    check(wait_healthy(c), "transfers recover after Postgres returns")
    check(not c.retry_until_applied(), "every key is applied by a plain retry")
    c.invariants("postgres outage")


def scenario_fraud_outage(c):
    mode = "fail-open" if FAIL_OPEN else "fail-closed"
    print(f"\n[5] fraud-service unreachable (FRAUD_FAIL_OPEN={'true' if FAIL_OPEN else 'false'}, expecting {mode})")
    set_enabled("fraud", False)
    results = c.burst(4, threads=2)
    set_enabled("fraud", True)
    statuses = sorted(r[1][0] for r in results)
    if FAIL_OPEN:
        check(all(s == 201 for s in statuses), f"fail-open accepts transfers while fraud is down (statuses {statuses})")
        c.invariants("fraud outage (fail-open)")
    else:
        check(all(s == 400 for s in statuses), f"fail-closed rejects transfers while fraud is down (statuses {statuses})")
        c.invariants("fraud outage (fail-closed)", expect_unaccepted=[r[0] for r in results])
    time.sleep(2)
    check(wait_healthy(c), "transfers are accepted again once fraud returns")


def scenario_redpanda_outage(c):
    print("\n[6] Redpanda unreachable: the outbox absorbs the outage and then drains")
    set_enabled("redpanda", False)
    results = c.burst(6, threads=3)
    statuses = sorted(r[1][0] for r in results)
    check(all(s == 201 for s in statuses), f"transfers do not depend on the broker (statuses {statuses})")
    time.sleep(3)
    backlog = c.outbox_open()
    check(backlog > 0, f"events wait in the outbox while the broker is down ({backlog} unpublished)")
    set_enabled("redpanda", True)
    deadline = time.time() + OUTBOX_DRAIN_SECONDS
    while time.time() < deadline and c.outbox_open() > 0:
        time.sleep(3)
    check(c.outbox_open() == 0, f"outbox drains within {OUTBOX_DRAIN_SECONDS}s of the broker returning")
    check(c.outbox_quarantined() == 0, "no event was quarantined by the outage")
    age = outbox_oldest_seconds()
    if age is None:
        print("  skip transactions_outbox_oldest_seconds not readable from the host")
    else:
        check(age < 60, f"transactions_outbox_oldest_seconds recovered ({age:.0f}s)")
    c.invariants("redpanda outage")


SCENARIOS = [
    scenario_gateway_upstream_latency,
    scenario_gateway_upstream_outage,
    scenario_postgres_latency,
    scenario_postgres_outage,
    scenario_fraud_outage,
    scenario_redpanda_outage,
]


def main():
    selected = sys.argv[1:]
    heal()
    customer = Customer()
    print(f"customer {customer.user_id}, accounts {customer.accounts}, FRAUD_FAIL_OPEN={FAIL_OPEN}")
    check(wait_healthy(customer), "baseline transfer succeeds through the proxies")
    for scenario in SCENARIOS:
        if selected and not any(s in scenario.__name__ for s in selected):
            continue
        try:
            scenario(customer)
        finally:
            heal()
    if failures:
        print(f"\n{len(failures)} check(s) failed:")
        for message in failures:
            print(f"  - {message}")
        return 1
    print("\nall chaos checks passed")
    return 0


if __name__ == "__main__":
    sys.exit(main())
