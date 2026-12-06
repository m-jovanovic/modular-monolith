from __future__ import annotations

from dataclasses import dataclass
from uuid import UUID

from modular_monolith.common.domain import Result
from modular_monolith.common.kernel import AppException, Clock
from modular_monolith.modules.orders.database.orders_db import OrdersDb
from modular_monolith.modules.orders.domain import Customer
from modular_monolith.modules.users.contracts import UserRegisteredIntegrationEvent


@dataclass(frozen=True)
class UpsertCustomerCommand:
    customer_id: UUID
    email: str
    first_name: str
    last_name: str


class UpsertCustomerCommandHandler:
    def __init__(self, clock: Clock, db: OrdersDb) -> None:
        self._clock = clock
        self._db = db

    async def handle(self, command: UpsertCustomerCommand) -> Result[None]:
        existing = await self._db.get_customer(command.customer_id)
        if existing is None:
            created = Customer.create(
                customer_id=command.customer_id,
                email=command.email,
                first_name=command.first_name,
                last_name=command.last_name,
                created_at_utc=self._clock(),
            )
            self._db.insert_customer(created)
        else:
            existing.update_name(command.first_name, command.last_name)
            self._db.update_customer(existing)
        await self._db.save_changes()
        return Result.success()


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
            raise AppException("UpsertCustomerCommand", res.error)
