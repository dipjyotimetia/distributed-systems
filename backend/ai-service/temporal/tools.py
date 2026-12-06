"""Read-only banking tool activities used by the durable agent."""

from __future__ import annotations

import asyncio
import json
import os
from typing import Any

import grpc
import httpx
from temporalio import activity

from accounts_client import ApiClient as AccountsApiClient
from accounts_client import Configuration as AccountsConfiguration
from accounts_client.api.accounts_api import AccountsApi
from accounts_client.exceptions import ApiException as AccountsApiException
from disputes_client import ApiClient as DisputesApiClient
from disputes_client import Configuration as DisputesConfiguration
from disputes_client.api.disputes_api import DisputesApi
from disputes_client.exceptions import ApiException as DisputesApiException
from gen import research_pb2, research_pb2_grpc
from transactions_client import ApiClient as TransactionsApiClient
from transactions_client import Configuration as TransactionsConfiguration
from transactions_client.api.transactions_api import TransactionsApi
from transactions_client.exceptions import ApiException as TransactionsApiException

from temporal.models import ToolCall, ToolResult

ACCOUNTS_URL = os.environ.get("ACCOUNTS_SERVICE_URL", "http://accounts-service:8080").rstrip("/")
TRANSACTIONS_URL = os.environ.get("TRANSACTIONS_SERVICE_URL", "http://transactions-service:8080").rstrip("/")
DISPUTES_URL = os.environ.get("DISPUTES_SERVICE_URL", "http://disputes-service:8080").rstrip("/")
KNOWLEDGE_URL = os.environ.get("KNOWLEDGE_SERVICE_URL", "http://knowledge-service:8080").rstrip("/")
# Internal (operator) token for knowledge-service. It sees every document, so it is used ONLY for
# the research workflow's POLICY lookup (payload internal_scope="policy"), never on a customer's
# behalf. No default: check_tool_credentials() fails worker start-up without it in live-tools mode.
INTERNAL_POLICY_SCOPE = "policy"
KYC_HTTP_URL = os.environ.get("KYC_STATUS_URL", "").rstrip("/")  # optional HTTP facade
FRONTEND_KYC_URL = os.environ.get("KYC_PROXY_URL", "").rstrip("/")
_NO_TOKEN = "This tool needs the signed-in customer's token; none was provided."


def _tools_live() -> bool:
    return os.environ.get("AI_PROVIDER_MODE", "live") != "fixture" or bool(os.environ.get("AI_TOOLS_LIVE"))


def _knowledge_internal_token() -> str:
    token = os.environ.get("KNOWLEDGE_INTERNAL_TOKEN", "").strip()
    if not token:
        raise RuntimeError("KNOWLEDGE_INTERNAL_TOKEN must be set (no default)")
    return token


def check_tool_credentials() -> None:
    """Called at worker start-up: live tools need their service credentials (no fallbacks)."""
    if _tools_live():
        _knowledge_internal_token()


def _auth_headers(token: str) -> dict[str, str]:
    headers = {"Accept": "application/json"}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    return headers


@activity.defn(name="getBalance")
async def get_balance(account_id: str, auth_token: str = "") -> ToolResult:
    if os.environ.get("AI_PROVIDER_MODE", "live") == "fixture" and not os.environ.get("AI_TOOLS_LIVE"):
        return ToolResult(
            name="get_balance",
            call_id="",
            content=json.dumps(
                {
                    "accountId": account_id,
                    "balance": 1234.56,
                    "currency": "USD",
                    "source": "fixture",
                }
            ),
        )
    loaded = await asyncio.to_thread(_account_balance, account_id, auth_token)
    if isinstance(loaded, AccountsApiException):
        return ToolResult(name="get_balance", call_id="", content="", error=f"accounts-service returned {loaded.status}")
    return ToolResult(name="get_balance", call_id="", content=loaded)


@activity.defn(name="listTransactions")
async def list_transactions(
    auth_token: str = "",
    account_id: str | None = None,
    limit: int = 10,
) -> ToolResult:
    if os.environ.get("AI_PROVIDER_MODE", "live") == "fixture" and not os.environ.get("AI_TOOLS_LIVE"):
        return ToolResult(
            name="list_transactions",
            call_id="",
            content=json.dumps(
                {
                    "items": [
                        {
                            "id": 101,
                            "accountId": account_id or "1",
                            "amount": -42.50,
                            "type": "PURCHASE",
                            "status": "SETTLED",
                        }
                    ],
                    "source": "fixture",
                }
            ),
        )
    loaded = await asyncio.to_thread(_transaction_list, auth_token, account_id, limit)
    if isinstance(loaded, TransactionsApiException):
        return ToolResult(name="list_transactions", call_id="", content="", error=f"transactions-service returned {loaded.status}")
    return ToolResult(name="list_transactions", call_id="", content=loaded)


@activity.defn(name="getKycStatus")
async def get_kyc_status(auth_token: str = "") -> ToolResult:
    if os.environ.get("AI_PROVIDER_MODE", "live") == "fixture" and not os.environ.get("AI_TOOLS_LIVE"):
        return ToolResult(
            name="get_kyc_status",
            call_id="",
            content=json.dumps({"status": "APPROVED", "source": "fixture"}),
        )
    # Prefer an explicit HTTP proxy if configured (frontend/gateway); otherwise fixture-like stub.
    url = KYC_HTTP_URL or FRONTEND_KYC_URL
    if not url:
        return ToolResult(
            name="get_kyc_status",
            call_id="",
            content=json.dumps(
                {
                    "status": "UNKNOWN",
                    "note": "KYC_STATUS_URL not configured; gRPC KYC is frontend-only",
                }
            ),
        )
    async with httpx.AsyncClient(timeout=10.0) as client:
        resp = await client.get(url, headers=_auth_headers(auth_token))
        if resp.status_code >= 400:
            return ToolResult(
                name="get_kyc_status",
                call_id="",
                content="",
                error=f"kyc status returned {resp.status_code}",
            )
        return ToolResult(name="get_kyc_status", call_id="", content=resp.text)


@activity.defn(name="getDisputeStatus")
async def get_dispute_status(case_id: int, auth_token: str = "") -> ToolResult:
    if os.environ.get("AI_PROVIDER_MODE", "live") == "fixture" and not os.environ.get("AI_TOOLS_LIVE"):
        return ToolResult(
            name="get_dispute_status",
            call_id="",
            content=json.dumps(
                {
                    "id": case_id,
                    "status": "OPEN",
                    "investigationStage": "OPERATOR_REVIEW",
                    "source": "fixture",
                }
            ),
        )
    loaded = await asyncio.to_thread(_dispute_case, case_id, auth_token)
    if isinstance(loaded, DisputesApiException):
        return ToolResult(name="get_dispute_status", call_id="", content="", error=f"disputes-service returned {loaded.status}")
    return ToolResult(name="get_dispute_status", call_id="", content=loaded)


@activity.defn(name="searchKnowledge")
async def search_knowledge(
    query: str,
    auth_token: str = "",
    doc_type: str | None = None,
    limit: int = 5,
    internal_policy: bool = False,
) -> ToolResult:
    if os.environ.get("AI_PROVIDER_MODE", "live") == "fixture" and not os.environ.get("AI_TOOLS_LIVE"):
        return ToolResult(
            name="search_knowledge",
            call_id="",
            content=json.dumps(
                {
                    "query": query,
                    "hits": [
                        {
                            "documentId": "00000000-0000-4000-8000-000000000001",
                            "title": "Dispute Timeframe",
                            "docType": "POLICY",
                            "score": 0.91,
                            "excerpt": "Customers may file a transfer dispute within 60 calendar days of settlement.",
                            "citations": ["Dispute Timeframe#chunk-0"],
                        }
                    ],
                    "source": "fixture",
                }
            ),
        )
    if internal_policy:
        doc_type = "POLICY"
    elif not auth_token:
        return ToolResult(name="search_knowledge", call_id="", content="", error=_NO_TOKEN)
    loaded = await asyncio.to_thread(_knowledge_search, query, auth_token, doc_type, limit, internal_policy)
    if isinstance(loaded, str) and loaded.startswith("ERROR:"):
        return ToolResult(name="search_knowledge", call_id="", content="", error=loaded)
    return ToolResult(name="search_knowledge", call_id="", content=loaded)


@activity.defn(name="getDocumentExcerpt")
async def get_document_excerpt(document_id: str, auth_token: str = "", max_chars: int = 1200) -> ToolResult:
    if os.environ.get("AI_PROVIDER_MODE", "live") == "fixture" and not os.environ.get("AI_TOOLS_LIVE"):
        return ToolResult(
            name="get_document_excerpt",
            call_id="",
            content=json.dumps(
                {
                    "documentId": document_id,
                    "title": "Dispute Timeframe",
                    "excerpt": "Customers may file a transfer dispute within 60 calendar days of the settlement date.",
                    "citations": ["Dispute Timeframe"],
                    "source": "fixture",
                }
            ),
        )
    if not auth_token:
        return ToolResult(name="get_document_excerpt", call_id="", content="", error=_NO_TOKEN)
    loaded = await asyncio.to_thread(_knowledge_excerpt, document_id, auth_token, max_chars)
    if isinstance(loaded, str) and loaded.startswith("ERROR:"):
        return ToolResult(name="get_document_excerpt", call_id="", content="", error=loaded)
    return ToolResult(name="get_document_excerpt", call_id="", content=loaded)


@activity.defn(name="executeTool")
async def execute_tool(payload: dict[str, Any]) -> ToolResult:
    """Dispatch a single allow-listed tool call."""
    call = ToolCall(
        name=str(payload.get("name") or ""),
        arguments=dict(payload.get("arguments") or {}),
        call_id=str(payload.get("call_id") or ""),
    )
    auth_token = str(payload.get("auth_token") or "")
    name = call.name
    args = call.arguments or {}
    if payload.get("internal_scope") == INTERNAL_POLICY_SCOPE:
        # Set only by workflow code (research workflow), never from model output: the agent
        # workflow builds executeTool payloads from fixed keys. POLICY search is the only
        # operation allowed with the internal token.
        if name != "search_knowledge":
            return ToolResult(name=name, call_id=call.call_id, content="", error="internal scope allows POLICY search only")
        result = await search_knowledge(
            query=str(args.get("query") or ""),
            limit=int(args.get("limit") or 5),
            internal_policy=True,
        )
        result.call_id = call.call_id
        return result
    if not auth_token:
        # Customer tools act as the customer only; there is no service-token fallback.
        return ToolResult(name=name, call_id=call.call_id, content="", error=_NO_TOKEN)
    if name == "get_balance":
        result = await get_balance(str(args.get("account_id", "")), auth_token)
    elif name == "list_transactions":
        result = await list_transactions(
            auth_token=auth_token,
            account_id=str(args["account_id"]) if args.get("account_id") is not None else None,
            limit=int(args.get("limit") or 10),
        )
    elif name == "get_kyc_status":
        result = await get_kyc_status(auth_token)
    elif name == "get_dispute_status":
        result = await get_dispute_status(int(args.get("case_id") or 0), auth_token)
    elif name == "search_knowledge":
        result = await search_knowledge(
            query=str(args.get("query") or ""),
            auth_token=auth_token,
            doc_type=str(args["doc_type"]) if args.get("doc_type") is not None else None,
            limit=int(args.get("limit") or 5),
        )
    elif name == "get_document_excerpt":
        result = await get_document_excerpt(
            document_id=str(args.get("document_id") or ""),
            auth_token=auth_token,
            max_chars=int(args.get("max_chars") or 1200),
        )
    elif name == "list_mandates":
        from temporal.mandate_tools import list_mandates_tool

        result = await list_mandates_tool(auth_token)
    else:
        return ToolResult(name=name, call_id=call.call_id, content="", error=f"unknown tool {name}")
    result.call_id = call.call_id
    return result


@activity.defn(name="loadDisputeContext")
async def load_dispute_context(payload: dict[str, Any]) -> dict[str, Any]:
    """Load dispute case context for multi-agent research via internal API."""
    case_id = int(payload.get("case_id") or 0)
    if os.environ.get("AI_PROVIDER_MODE", "live") == "fixture" and not os.environ.get("AI_TOOLS_LIVE"):
        return {
            "id": case_id,
            "transferId": 9001,
            "reason": "Customer reports unauthorized transfer",
            "status": "ESCALATED",
            "investigationStage": "OPERATOR_REVIEW",
            "evidenceRequest": {
                "prompt": "Please describe the unrecognized merchant",
                "response": "I never shopped at that store",
            },
            "aiDraft": None,
            "source": "fixture",
        }
    token = str(payload.get("internal_token") or os.environ.get("DISPUTES_INTERNAL_TOKEN", ""))
    return await asyncio.to_thread(_research_context, case_id, token)


@activity.defn(name="saveDisputeAiDraft")
async def save_dispute_ai_draft(payload: dict[str, Any]) -> dict[str, Any]:
    """Persist an AI draft on the dispute case (signals investigation workflow)."""
    case_id = int(payload.get("case_id") or 0)
    draft = dict(payload.get("draft") or {})
    if os.environ.get("AI_PROVIDER_MODE", "live") == "fixture" and not os.environ.get("AI_TOOLS_LIVE"):
        return {"id": case_id, "aiDraft": draft, "source": "fixture"}
    token = str(payload.get("internal_token") or os.environ.get("DISPUTES_INTERNAL_TOKEN", ""))
    return await asyncio.to_thread(_research_draft, case_id, token, draft)


def _dump(value: Any) -> str:
    if hasattr(value, "to_json"):
        return value.to_json()
    return json.dumps(value)


def _account_balance(account_id: str, token: str) -> str | AccountsApiException:
    api = AccountsApi(AccountsApiClient(AccountsConfiguration(host=ACCOUNTS_URL)))
    try:
        return _dump(api.get_account_balance(int(account_id), _headers=_auth_headers(token), _request_timeout=10))
    except AccountsApiException as exc:
        return exc


def _transaction_list(token: str, account_id: str | None, limit: int) -> str | TransactionsApiException:
    api = TransactionsApi(TransactionsApiClient(TransactionsConfiguration(host=TRANSACTIONS_URL)))
    try:
        body = api.list_transactions(
            account_id=int(account_id) if account_id else None,
            size=max(1, min(limit, 50)),
            _headers=_auth_headers(token),
            _request_timeout=10,
        )
        return _dump(body)
    except TransactionsApiException as exc:
        return exc


def _dispute_case(case_id: int, token: str) -> str | DisputesApiException:
    api = DisputesApi(DisputesApiClient(DisputesConfiguration(host=DISPUTES_URL)))
    try:
        return _dump(api.get_dispute(case_id, _headers=_auth_headers(token), _request_timeout=10))
    except DisputesApiException as exc:
        return exc


def _research_stub() -> research_pb2_grpc.DisputeResearchStub:
    address = os.environ.get("DISPUTES_GRPC_ADDRESS", "disputes-service:9096")
    return research_pb2_grpc.DisputeResearchStub(grpc.insecure_channel(address))


def _research_metadata(token: str) -> list[tuple[str, str]]:
    return [("x-internal-token", token)] if token else []


def _research_context(case_id: int, token: str) -> dict[str, Any]:
    reply = _research_stub().GetContext(
        research_pb2.GetContextRequest(case_id=case_id),
        metadata=_research_metadata(token),
        timeout=10,
    )
    return json.loads(reply.json)


def _research_draft(case_id: int, token: str, draft: dict[str, Any]) -> dict[str, Any]:
    reply = _research_stub().SaveDraft(
        research_pb2.SaveDraftRequest(case_id=case_id, draft_json=json.dumps(draft)),
        metadata=_research_metadata(token),
        timeout=10,
    )
    return json.loads(reply.json)


def _knowledge_headers(token: str) -> dict[str, str]:
    """Customer-scoped headers. Never falls back to the internal token."""
    if not token:
        raise ValueError(_NO_TOKEN)
    return {
        "Accept": "application/json",
        "Content-Type": "application/json",
        "Authorization": f"Bearer {token}",
    }


def _knowledge_internal_headers() -> dict[str, str]:
    return {
        "Accept": "application/json",
        "Content-Type": "application/json",
        "X-Internal-Token": _knowledge_internal_token(),
    }


def _knowledge_search(
    query: str, token: str, doc_type: str | None, limit: int, internal_policy: bool = False
) -> str:
    payload: dict[str, Any] = {"query": query, "limit": max(1, min(limit, 20))}
    if internal_policy:
        payload["docType"] = "POLICY"
        headers = _knowledge_internal_headers()
    else:
        if doc_type:
            payload["docType"] = doc_type
        headers = _knowledge_headers(token)
    try:
        with httpx.Client(timeout=10.0) as client:
            resp = client.post(
                f"{KNOWLEDGE_URL}/api/v1/knowledge/search",
                headers=headers,
                json=payload,
            )
            if resp.status_code >= 400:
                return f"ERROR: knowledge-service returned {resp.status_code}"
            return resp.text
    except httpx.HTTPError as exc:
        return f"ERROR: knowledge-service unreachable ({exc})"


def _knowledge_excerpt(document_id: str, token: str, max_chars: int) -> str:
    try:
        with httpx.Client(timeout=10.0) as client:
            resp = client.get(
                f"{KNOWLEDGE_URL}/api/v1/knowledge/documents/{document_id}/excerpt",
                headers=_knowledge_headers(token),
                params={"maxChars": max_chars},
            )
            if resp.status_code >= 400:
                return f"ERROR: knowledge-service returned {resp.status_code}"
            return resp.text
    except httpx.HTTPError as exc:
        return f"ERROR: knowledge-service unreachable ({exc})"
