from __future__ import annotations

from orbit.modules.orders.application.abstractions.unit_of_work import OrdersUnitOfWork
from orbit.modules.orders.domain import CustomerRepository
from orbit.modules.users.integration_events import UserProfileUpdatedIntegrationEvent


class UserProfileUpdatedIntegrationEventHandler:
    def __init__(self, repo: CustomerRepository, uow: OrdersUnitOfWork) -> None:
        self._repo = repo
        self._uow = uow

    async def handle(self, ev: UserProfileUpdatedIntegrationEvent) -> None:
        existing = await self._repo.get_by_id(ev.user_id)
        if existing is None:
            return
        existing.update_name(ev.first_name, ev.last_name)
        self._repo.update(existing)
        await self._uow.save_changes()
