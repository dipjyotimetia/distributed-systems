# coding: utf-8

from typing import ClassVar, Dict, List, Tuple  # noqa: F401

from pydantic import Field, StrictStr
from typing import Any, List, Optional
from typing_extensions import Annotated
from ai_contract.models.alertmanager_webhook import AlertmanagerWebhook
from ai_contract.models.ops_alerts_accepted import OpsAlertsAccepted
from ai_contract.models.ops_incident import OpsIncident
from ai_contract.security_api import get_token_bearerAuth, get_token_opsWebhookToken

class BaseOpsIncidentsApi:
    subclasses: ClassVar[Tuple] = ()

    def __init_subclass__(cls, **kwargs):
        super().__init_subclass__(**kwargs)
        BaseOpsIncidentsApi.subclasses = BaseOpsIncidentsApi.subclasses + (cls,)
    async def get_ops_incident(
        self,
        incidentId: StrictStr,
    ) -> OpsIncident:
        ...


    async def list_ops_incidents(
        self,
        limit: Optional[Annotated[int, Field(le=50, strict=True, ge=1)]],
    ) -> List[OpsIncident]:
        ...


    async def ops_alerts_webhook(
        self,
        alertmanager_webhook: AlertmanagerWebhook,
    ) -> OpsAlertsAccepted:
        """Bearer token OPS_WEBHOOK_TOKEN, compared in constant time. 503 when the token is not configured. Each alert with status \&quot;firing\&quot; starts workflow opsIncidentTriageV1 with id ops-incident-{fingerprint}-{startsAt epoch}; an id that already exists is counted as skipped. """
        ...
