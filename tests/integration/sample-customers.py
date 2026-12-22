"""Check the customers in database/seeds/sample-customers.sql through the running app.

The seed writes to every service's schema directly, so a migration can break it without
any service's own tests noticing. Load the seed first, then pass the frontend's address.
"""

import importlib
import sys
import uuid
from decimal import Decimal

smoke = importlib.import_module("kubernetes-smoke")

PASSWORD = "Kookaburra7"
CUSTOMERS = {
    "mia.nguyen": {"300100201": "CHECKING", "300100202": "SAVINGS", "300100203": "CREDIT"},
    "priya.sharma": {"300100204": "CHECKING", "300100205": "SAVINGS"},
    "jack.oconnor": {"300100206": "CHECKING"},
}


def money(value):
    return Decimal(str(value))


def main(frontend):
    sessions, accounts = {}, {}
    for username, expected in CUSTOMERS.items():
        token = smoke.frontend_login(frontend, username, PASSWORD)["token"]
        sessions[username] = {"Authorization": f"Bearer {token}"}
        mine = smoke.get_json(frontend, "/api/v1/accounts", headers=sessions[username])
        assert {item["accountNumber"]: item["accountType"] for item in mine} == expected, mine
        accounts.update({item["accountNumber"]: item for item in mine})
        assert smoke.get_json(frontend, "/api/v1/transactions/recent", headers=sessions[username])

    mia = sessions["mia.nguyen"]

    def get(path):
        return smoke.get_json(frontend, path, headers=mia)

    everyday, savings, credit = (accounts[number] for number in CUSTOMERS["mia.nguyen"])
    assert money(credit["balance"]) < 0, credit
    assert money(credit["availableBalance"]) == money(credit["creditLimit"]) + money(credit["balance"]), credit
    card = get(f"/api/v1/accounts/{credit['id']}/credit-card")
    assert card["activity"], card
    assert {item["accountId"] for item in get("/api/v1/cards")["cards"]} == {str(everyday["id"]), str(credit["id"])}
    assert {item["rail"] for item in get("/api/v1/transactions/payees")} == {"ACCOUNT", "PAYID", "BPAY"}
    assert [item["status"] for item in get("/api/v1/transactions/scheduled-payments")] == ["ACTIVE"]
    consents = get("/api/v1/openbanking/consents")["consents"]
    assert sorted(item["status"] for item in consents) == ["ACTIVE", "REVOKED"], consents

    # The seeded balances must also work with the real ledger, not only read back.
    smoke.get_json(
        frontend,
        "/api/v1/transactions/transfer",
        201,
        {"fromAccountId": everyday["id"], "toAccountId": savings["id"], "amount": 12.5, "description": "Kyoto trip"},
        {**mia, "Idempotency-Key": str(uuid.uuid4())},
    )
    after = {item["accountNumber"]: money(item["balance"]) for item in get("/api/v1/accounts")}
    assert after["300100201"] == money(everyday["balance"]) - Decimal("12.5"), after
    assert after["300100202"] == money(savings["balance"]) + Decimal("12.5"), after
    print("Sample customers can sign in, and their accounts, cards, payees and history read back correctly.")


if __name__ == "__main__":
    main(sys.argv[1])
