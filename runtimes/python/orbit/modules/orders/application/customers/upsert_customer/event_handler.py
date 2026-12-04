from __future__ import annotations

from orbit.common.application import OrbitException
from orbit.modules.orders.application.customers.upsert_customer.command import UpsertCustomerCommand
from orbit.modules.orders.application.customers.upsert_customer.handler import UpsertCustomerCommandHandler
from orbit.modules.users.integration_events import UserRegisteredIntegrationEvent


class UserRegisteredIntegrationEventHandler:
    def __init__(self, handler: UpsertCustomerCommandHandler) -> None:
        self._handler = handler

    async def handle(self, ev: UserRegisteredIntegrationEvent) -> None:
        res = await self._handler.handle(
            UpsertCustomerCommand(
                customer_id=ev.user_id,
                email=ev.email,
                first_name=ev.first_name,
                last_name=ev.last_name,
            )
        )
        if res.is_failure:
            raise OrbitException("UpsertCustomerCommand", res.error)
