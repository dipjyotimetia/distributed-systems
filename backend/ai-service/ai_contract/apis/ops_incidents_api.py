# coding: utf-8

from typing import Dict, List  # noqa: F401
import importlib
import pkgutil

from ai_contract.apis.ops_incidents_api_base import BaseOpsIncidentsApi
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
from pydantic import Field, StrictStr
from typing import Any, List, Optional
from typing_extensions import Annotated
from ai_contract.models.alertmanager_webhook import AlertmanagerWebhook
from ai_contract.models.ops_alerts_accepted import OpsAlertsAccepted
from ai_contract.models.ops_incident import OpsIncident
from ai_contract.security_api import get_token_bearerAuth, get_token_opsWebhookToken

router = APIRouter()

ns_pkg = ai_contract.impl
for _, name, _ in pkgutil.iter_modules(ns_pkg.__path__, ns_pkg.__name__ + "."):
    importlib.import_module(name)


@router.get(
    "/api/v1/ops/incidents/{incidentId}",
    responses={
        200: {"model": OpsIncident, "description": "Incident"},
        401: {"description": "Missing or invalid token"},
        403: {"description": "ADMIN role required"},
        404: {"description": "No incident triage workflow has this id"},
    },
    tags=["ops-incidents"],
    summary="One incident and its brief (ADMIN)",
    response_model_by_alias=True,
)
async def get_ops_incident(
    incidentId: StrictStr = Path(..., description=""),
    token_bearerAuth: TokenModel = Security(
        get_token_bearerAuth
    ),
) -> OpsIncident:
    if not BaseOpsIncidentsApi.subclasses:
        raise HTTPException(status_code=500, detail="Not implemented")
    return await BaseOpsIncidentsApi.subclasses[0]().get_ops_incident(incidentId)


@router.get(
    "/api/v1/ops/incidents",
    responses={
        200: {"model": List[OpsIncident], "description": "Incidents, newest first"},
        401: {"description": "Missing or invalid token"},
        403: {"description": "ADMIN role required"},
    },
    tags=["ops-incidents"],
    summary="Recent incidents with status and brief where finished (ADMIN)",
    response_model_by_alias=True,
)
async def list_ops_incidents(
    limit: Optional[Annotated[int, Field(le=50, strict=True, ge=1)]] = Query(25, description="", alias="limit", ge=1, le=50),
    token_bearerAuth: TokenModel = Security(
        get_token_bearerAuth
    ),
) -> List[OpsIncident]:
    if not BaseOpsIncidentsApi.subclasses:
        raise HTTPException(status_code=500, detail="Not implemented")
    return await BaseOpsIncidentsApi.subclasses[0]().list_ops_incidents(limit)


@router.post(
    "/api/v1/ops/alerts",
    responses={
        202: {"model": OpsAlertsAccepted, "description": "Alerts accepted"},
        400: {"description": "Malformed payload"},
        401: {"description": "Missing or wrong token"},
        503: {"description": "Webhook not configured, or Temporal unavailable (Alertmanager retries)"},
    },
    tags=["ops-incidents"],
    summary="Alertmanager webhook (v4 payload) that starts incident triage",
    response_model_by_alias=True,
)
async def ops_alerts_webhook(
    alertmanager_webhook: AlertmanagerWebhook = Body(None, description=""),
    token_opsWebhookToken: TokenModel = Security(
        get_token_opsWebhookToken
    ),
) -> OpsAlertsAccepted:
    """Bearer token OPS_WEBHOOK_TOKEN, compared in constant time. 503 when the token is not configured. Each alert with status \&quot;firing\&quot; starts workflow opsIncidentTriageV1 with id ops-incident-{fingerprint}-{startsAt epoch}; an id that already exists is counted as skipped. """
    if not BaseOpsIncidentsApi.subclasses:
        raise HTTPException(status_code=500, detail="Not implemented")
    return await BaseOpsIncidentsApi.subclasses[0]().ops_alerts_webhook(alertmanager_webhook)
