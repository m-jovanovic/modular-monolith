from __future__ import annotations

from modular_monolith.modules.orders.features.upsert_customer import (
    UpsertCustomerCommandHandler,
    upsert_customer_profile,
)
from modular_monolith.modules.users.contracts import UserProfileUpdatedIntegrationEvent


class UserProfileUpdatedIntegrationEventHandler:
    def __init__(self, handler: UpsertCustomerCommandHandler) -> None:
        self._handler = handler

    async def handle(self, ev: UserProfileUpdatedIntegrationEvent) -> None:
        await upsert_customer_profile(self._handler, ev)
