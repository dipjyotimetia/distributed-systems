# coding: utf-8

from typing import ClassVar, Dict, List, Tuple  # noqa: F401

from typing import Any, List
from ai_contract.models.agent_payment_status import AgentPaymentStatus


class BaseAgentPaymentsApi:
    subclasses: ClassVar[Tuple] = ()

    def __init_subclass__(cls, **kwargs):
        super().__init_subclass__(**kwargs)
        BaseAgentPaymentsApi.subclasses = BaseAgentPaymentsApi.subclasses + (cls,)
    async def list_agent_payments(
        self,
        authorization: str,
    ) -> List[AgentPaymentStatus]:
        ...


    async def get_agent_payment(
        self,
        authorization: str,
        workflowId: str,
    ) -> AgentPaymentStatus:
        ...


    async def confirm_agent_payment(
        self,
        authorization: str,
        workflowId: str,
    ) -> AgentPaymentStatus:
        """Calls transactions-service POST /mandates/{id}/confirmations with the caller&#39;s JWT, then signals confirmPaymentV1 with the token and that JWT. """
        ...


    async def reject_agent_payment(
        self,
        authorization: str,
        workflowId: str,
    ) -> AgentPaymentStatus:
        ...
