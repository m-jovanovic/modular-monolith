from __future__ import annotations

from modular_monolith.common.infrastructure import ModuleDatabase
from modular_monolith.modules.orders.database.customer_repository import CustomerRepository
from modular_monolith.modules.users.contracts import UserProfileUpdatedIntegrationEvent


class UserProfileUpdatedIntegrationEventHandler:
    def __init__(self, repo: CustomerRepository, db: ModuleDatabase) -> None:
        self._repo = repo
        self._db = db

    async def handle(self, ev: UserProfileUpdatedIntegrationEvent) -> None:
        existing = await self._repo.get_by_id(ev.user_id)
        if existing is None:
            return
        existing.update_name(ev.first_name, ev.last_name)
        self._repo.update(existing)
        await self._db.save_changes()
