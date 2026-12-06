# coding: utf-8

from typing import Dict, List  # noqa: F401
import importlib
import pkgutil

from ai_contract.apis.agent_payments_api_base import BaseAgentPaymentsApi
import ai_contract.impl

from fastapi import (  # noqa: F401
    APIRouter,
    Body,
    Cookie,
    Depends,
    Form,
    Header,
    HTTPException,
    Path,
    Query,
    Response,
    Security,
    status,
)

from ai_contract.models.extra_models import TokenModel  # noqa: F401
from pydantic import StrictStr
from typing import Any, List
from ai_contract.models.agent_payment_status import AgentPaymentStatus


router = APIRouter()

ns_pkg = ai_contract.impl
for _, name, _ in pkgutil.iter_modules(ns_pkg.__path__, ns_pkg.__name__ + "."):
    importlib.import_module(name)


@router.post(
    "/api/v1/agent/payments/{workflowId}/confirm",
    responses={
        202: {"model": AgentPaymentStatus, "description": "Confirmation accepted"},
        401: {"description": "Missing or invalid bearer token"},
        404: {"description": "Not found, or not agent-pay-u{callerId}-*"},
        409: {"description": "Not awaiting confirmation"},
        503: {"description": "Agent payments disabled or workflow service unavailable"},
    },
    tags=["agent-payments"],
    summary="Customer step-up confirmation",
    response_model_by_alias=True,
)
async def confirm_agent_payment(
    authorization: StrictStr = Header(None, description=""),
    workflowId: StrictStr = Path(..., description=""),
) -> AgentPaymentStatus:
    """Calls transactions-service POST /mandates/{id}/confirmations with the caller&#39;s JWT, then signals confirmPaymentV1 with the token and that JWT. """
    if not BaseAgentPaymentsApi.subclasses:
        raise HTTPException(status_code=500, detail="Not implemented")
    return await BaseAgentPaymentsApi.subclasses[0]().confirm_agent_payment(authorization, workflowId)


@router.get(
    "/api/v1/agent/payments/{workflowId}",
    responses={
        200: {"model": AgentPaymentStatus, "description": "Agent payment status"},
        401: {"description": "Missing or invalid bearer token"},
        404: {"description": "Not found, or not agent-pay-u{callerId}-*"},
        503: {"description": "Agent payments disabled or workflow service unavailable"},
    },
    tags=["agent-payments"],
    summary="Status of one agent payment",
    response_model_by_alias=True,
)
async def get_agent_payment(
    authorization: StrictStr = Header(None, description=""),
    workflowId: StrictStr = Path(..., description=""),
) -> AgentPaymentStatus:
    if not BaseAgentPaymentsApi.subclasses:
        raise HTTPException(status_code=500, detail="Not implemented")
    return await BaseAgentPaymentsApi.subclasses[0]().get_agent_payment(authorization, workflowId)


@router.get(
    "/api/v1/agent/payments",
    responses={
        200: {"model": List[AgentPaymentStatus], "description": "Agent payments"},
        401: {"description": "Missing or invalid bearer token"},
        503: {"description": "Agent payments disabled (AGENT_PAYMENTS_ENABLED&#x3D;false) or workflow service unavailable"},
    },
    tags=["agent-payments"],
    summary="The caller&#39;s agent payments, running ones first",
    response_model_by_alias=True,
)
async def list_agent_payments(
    authorization: StrictStr = Header(None, description=""),
) -> List[AgentPaymentStatus]:
    if not BaseAgentPaymentsApi.subclasses:
        raise HTTPException(status_code=500, detail="Not implemented")
    return await BaseAgentPaymentsApi.subclasses[0]().list_agent_payments(authorization)


@router.post(
    "/api/v1/agent/payments/{workflowId}/reject",
    responses={
        202: {"model": AgentPaymentStatus, "description": "Rejection accepted"},
        401: {"description": "Missing or invalid bearer token"},
        404: {"description": "Not found, or not agent-pay-u{callerId}-*"},
        409: {"description": "Not awaiting confirmation"},
        503: {"description": "Agent payments disabled or workflow service unavailable"},
    },
    tags=["agent-payments"],
    summary="Customer rejects a payment awaiting confirmation",
    response_model_by_alias=True,
)
async def reject_agent_payment(
    authorization: StrictStr = Header(None, description=""),
    workflowId: StrictStr = Path(..., description=""),
) -> AgentPaymentStatus:
    if not BaseAgentPaymentsApi.subclasses:
        raise HTTPException(status_code=500, detail="Not implemented")
    return await BaseAgentPaymentsApi.subclasses[0]().reject_agent_payment(authorization, workflowId)
