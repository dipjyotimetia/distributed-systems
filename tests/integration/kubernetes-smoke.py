"""Verify shared banking journeys and, when configured, a Kubernetes W3C trace."""

import http.cookies
import json
import os
import secrets
import sys
import time
import urllib.error
import urllib.request


def get_json(base, path, expected=200, body=None, headers=None):
    request = urllib.request.Request(
        base + path,
        data=json.dumps(body).encode() if body is not None else None,
        headers={"Content-Type": "application/json", **(headers or {})},
    )
    try:
        with urllib.request.urlopen(request, timeout=5) as response:
            if response.status != expected:
                raise RuntimeError(f"{path} returned HTTP {response.status}, expected {expected}")
            return json.load(response)
    except urllib.error.HTTPError as error:
        raise RuntimeError(f"{path} returned HTTP {error.code}, expected {expected}") from None


def frontend_login(base, username, password):
    """Log in through the frontend, which keeps the access token in an HttpOnly cookie
    (never in the body). Returns the body with the cookie's token added as "token"."""
    request = urllib.request.Request(
        base + "/api/v1/users/login",
        data=json.dumps({"usernameOrEmail": username, "password": password}).encode(),
        headers={"Content-Type": "application/json"},
    )
    try:
        with urllib.request.urlopen(request, timeout=6) as response:
            body = json.load(response)
            cookies = http.cookies.SimpleCookie()
            for header in response.headers.get_all("Set-Cookie") or []:
                cookies.load(header)
    except urllib.error.HTTPError as error:
        raise AssertionError(f"/api/v1/users/login returned HTTP {error.code}, expected 200") from None
    name = os.environ.get("MICROSVC_SESSION_COOKIE", "auth_token")
    if name not in cookies or not cookies[name].value:
        raise AssertionError(f"frontend login set no {name} cookie")
    return {**body, "token": cookies[name].value}


def main(frontend, jaeger, notifications):
    health = get_json(frontend, "/api/v1/healthz")
    assert health["status"] == "UP" and health["service"] == "frontend"

    user = "smoke" + secrets.token_hex(8)
    password = "T3st!" + secrets.token_hex(16)
    registration = get_json(frontend, "/api/v1/users/register", 201, {
        "username": user, "email": user + "@example.test", "password": password,
    })
    assert registration["username"] == user and registration["id"] > 0

    login = frontend_login(frontend, user, password)
    assert login["id"] == registration["id"]
    trace_id, parent_id = secrets.token_hex(16), secrets.token_hex(8)
    accounts = get_json(frontend, "/api/v1/accounts", headers={
        "Authorization": "Bearer " + login["token"],
        "traceparent": f"00-{trace_id}-{parent_id}-01",
    })
    assert accounts == [], "new user must have an empty account list"
    print("Frontend health, registration, login and account listing passed")

    if jaeger != "-":
        verify_trace(jaeger, trace_id)
    verify_notification(frontend, notifications, login)
    verify_workflows(frontend, login)


def verify_trace(jaeger, trace_id):

    expected_services = {"frontend", "api-gateway", "accounts-service"}
    observed = set()
    deadline = time.monotonic() + 60
    while time.monotonic() < deadline:
        try:
            payload = get_json(jaeger, "/api/traces/" + trace_id)
        except (RuntimeError, OSError):
            payload = {"data": []}
        for record in payload["data"]:
            services = {
                record["processes"][span["processID"]]["serviceName"]
                for span in record["spans"]
                if span["traceID"] == trace_id
            }
            observed = services
            if expected_services <= services:
                print(f"Trace {trace_id} contained spans from all three services")
                return
        time.sleep(2)
    raise SystemExit(f"Trace {trace_id} missing spans from {', '.join(sorted(expected_services - observed))}")


def verify_notification(frontend, notifications, login):
    auth = {"Authorization": "Bearer " + login["token"]}
    account = get_json(frontend, "/api/v1/accounts", 201, {
        "accountType": "CHECKING", "initialBalance": 0,
    }, auth)
    transaction = get_json(frontend, "/api/v1/transactions/deposit", 201, {
        "accountId": account["id"], "amount": 10, "description": "Kubernetes smoke deposit",
    }, auth)
    deadline = time.monotonic() + 45
    while time.monotonic() < deadline:
        # notification-service requires the caller's JWT and returns only their own notifications.
        events = get_json(notifications, "/api/v1/notifications/me", headers=auth) or []
        if any(event["transaction_id"] == transaction["id"] and event["status"] == "COMPLETED"
               for event in events):
            print("The deposit notification reached the consumer through Redpanda")
            return
        time.sleep(2)
    raise SystemExit("The deposit notification did not reach the consumer")


def verify_workflows(frontend, login):
    auth = {"Authorization": "Bearer " + login["token"]}
    source = get_json(frontend, "/api/v1/accounts", 201, {
        "accountType": "CHECKING", "initialBalance": 40,
    }, auth)
    destination = get_json(frontend, "/api/v1/accounts", 201, {
        "accountType": "SAVINGS", "initialBalance": 0,
    }, auth)
    transfer = get_json(frontend, "/api/v1/transactions/transfer", 201, {
        "fromAccountId": source["id"], "toAccountId": destination["id"],
        "amount": 10, "description": "Banking journey fixture",
    }, auth)
    assert transfer["status"] == "COMPLETED"
    dispute = get_json(frontend, "/api/v1/disputes", 201, {
        "transferId": transfer["id"], "reason": "Please review this transfer.",
    }, auth)
    detail = get_json(frontend, f"/api/v1/disputes/{dispute['id']}", headers=auth)
    assert detail["status"] == "OPEN" and detail["transferId"] == transfer["id"]

    base = f"/api/v1/accounts/{source['id']}/statement-jobs"
    job = get_json(frontend, base, 202, {}, {**auth, "Idempotency-Key": secrets.token_hex(16)})
    deadline = time.monotonic() + 60
    while time.monotonic() < deadline:
        items = get_json(frontend, base, headers=auth)["items"]
        status = next(item["status"] for item in items if item["id"] == job["id"])
        if status == "READY":
            statement = get_json(frontend, f"{base}/{job['id']}/download", headers=auth)
            assert statement["accountId"] == source["id"] and statement["balance"] == 30
            print("Transfer, dispute filing and asynchronous statement download passed")
            return
        if status == "FAILED":
            raise RuntimeError("Statement worker reported a failed export")
        time.sleep(2)
    raise RuntimeError("Statement export did not become ready")


if __name__ == "__main__":
    main(*sys.argv[1:])
