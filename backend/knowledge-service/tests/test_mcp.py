"""MCP server tests via the official SDK in-memory Client."""

from __future__ import annotations

import pytest
from mcp import Client
from mcp_server import mcp


@pytest.mark.anyio
async def test_list_tools_and_call_search(monkeypatch):
    def fake_search(query: str, limit: int = 5, doc_type: str | None = None, case_id: str | None = None):
        return {
            "query": query,
            "hits": [
                {
                    "documentId": "00000000-0000-4000-8000-000000000001",
                    "title": "Dispute Timeframe",
                    "docType": "POLICY",
                    "score": 0.9,
                    "excerpt": "60 calendar days",
                }
            ],
        }

    monkeypatch.setattr("mcp_server._search", fake_search)

    async with Client(mcp) as client:
        tools = await client.list_tools()
        names = {tool.name for tool in tools.tools}
        assert names == {"search_knowledge", "get_document_excerpt"}

        result = await client.call_tool(
            "search_knowledge",
            {"query": "dispute timeframe", "limit": 3, "doc_type": "POLICY"},
        )
        assert result.is_error is not True
        payload = result.structured_content or {}
        if "result" in payload and isinstance(payload["result"], dict):
            payload = payload["result"]
        assert payload.get("hits")
        assert "60 calendar days" in payload["hits"][0]["excerpt"]


@pytest.mark.anyio
async def test_document_resource(monkeypatch):
    doc_id = "00000000-0000-4000-8000-000000000002"

    def fake_excerpt(document_id: str, max_chars: int = 1200, case_id: str | None = None):
        assert document_id == doc_id
        return {
            "documentId": document_id,
            "title": "Unauthorized Transfer",
            "excerpt": "Prefer REQUEST_EVIDENCE before REFUND",
            "contentType": "text/markdown",
            "citations": ["Unauthorized Transfer"],
        }

    monkeypatch.setattr("mcp_server._excerpt", fake_excerpt)

    async with Client(mcp) as client:
        contents = await client.read_resource(f"knowledge://document/{doc_id}")
        text = contents.contents[0].text if contents.contents else ""
        assert "REQUEST_EVIDENCE" in text


class _FakeResponse:
    def __init__(self, body):
        self._body = body

    def raise_for_status(self):
        return None

    def json(self):
        return self._body


class _FakeHttp:
    """Records requests; GET /documents/{id} returns `meta`, everything else a small body."""

    def __init__(self, meta=None):
        self.meta = meta or {}
        self.calls = []

    def __call__(self, *args, **kwargs):
        return self

    def __enter__(self):
        return self

    def __exit__(self, *exc):
        return False

    def post(self, url, headers=None, json=None):
        self.calls.append(("POST", url, headers, json))
        return _FakeResponse({"query": json["query"], "hits": []})

    def get(self, url, headers=None, params=None):
        self.calls.append(("GET", url, headers, params))
        if url.endswith("/excerpt"):
            return _FakeResponse({"excerpt": "text"})
        return _FakeResponse(self.meta)


def _internal_only(monkeypatch):
    monkeypatch.delenv("KNOWLEDGE_USER_TOKEN", raising=False)
    monkeypatch.setenv("KNOWLEDGE_INTERNAL_TOKEN", "internal-token-for-tests-0123456789abcdef")


def test_user_token_is_forwarded_and_not_narrowed(monkeypatch):
    import mcp_server

    monkeypatch.setenv("KNOWLEDGE_USER_TOKEN", "customer.jwt.value")
    fake = _FakeHttp()
    monkeypatch.setattr(mcp_server.httpx, "Client", fake)
    mcp_server._search("receipt", doc_type="DISPUTE_EVIDENCE")
    _, _, headers, body = fake.calls[0]
    assert headers["Authorization"] == "Bearer customer.jwt.value"
    assert "X-Internal-Token" not in headers
    assert body["docType"] == "DISPUTE_EVIDENCE"


def test_internal_token_search_is_limited_to_policy(monkeypatch):
    import mcp_server

    _internal_only(monkeypatch)
    fake = _FakeHttp()
    monkeypatch.setattr(mcp_server.httpx, "Client", fake)
    mcp_server._search("anything")
    assert fake.calls[0][3]["docType"] == "POLICY"
    with pytest.raises(PermissionError):
        mcp_server._search("receipts", doc_type="DISPUTE_EVIDENCE")
    mcp_server._search("receipts", doc_type="DISPUTE_EVIDENCE", case_id="101")
    assert fake.calls[-1][3] == {"query": "receipts", "limit": 5, "docType": "DISPUTE_EVIDENCE", "caseId": "101"}


def test_internal_token_excerpt_requires_policy_or_case(monkeypatch):
    import mcp_server

    _internal_only(monkeypatch)
    doc_id = "00000000-0000-4000-8000-000000000003"
    fake = _FakeHttp(meta={"docType": "KYC_EVIDENCE", "visibility": "OWNER", "caseId": "101"})
    monkeypatch.setattr(mcp_server.httpx, "Client", fake)
    with pytest.raises(PermissionError):
        mcp_server._excerpt(doc_id)
    with pytest.raises(PermissionError):
        mcp_server._excerpt(doc_id, case_id="999")
    assert mcp_server._excerpt(doc_id, case_id="101") == {"excerpt": "text"}

    fake.meta = {"docType": "POLICY", "visibility": "PUBLIC_BANK", "caseId": None}
    assert mcp_server._excerpt(doc_id) == {"excerpt": "text"}


def test_missing_credentials_fail(monkeypatch):
    import mcp_server

    monkeypatch.delenv("KNOWLEDGE_USER_TOKEN", raising=False)
    monkeypatch.delenv("KNOWLEDGE_INTERNAL_TOKEN", raising=False)
    with pytest.raises(mcp_server.CredentialError):
        mcp_server._headers()
