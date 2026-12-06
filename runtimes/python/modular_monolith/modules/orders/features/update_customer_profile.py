from __future__ import annotations

from modular_monolith.modules.orders.database.orders_db import OrdersDb
from modular_monolith.modules.users.contracts import UserProfileUpdatedIntegrationEvent


class UserProfileUpdatedIntegrationEventHandler:
    def __init__(self, db: OrdersDb) -> None:
        self._db = db

    async def handle(self, ev: UserProfileUpdatedIntegrationEvent) -> None:
        existing = await self._db.get_customer(ev.user_id)
        if existing is None:
            return
        existing.update_name(ev.first_name, ev.last_name)
        self._db.update_customer(existing)
        await self._db.save_changes()
