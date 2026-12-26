from __future__ import annotations

from dataclasses import dataclass
from datetime import datetime
from uuid import UUID

from modular_monolith.common.domain import Result
from modular_monolith.common.kernel import AppException, Clock
from modular_monolith.modules.orders.database.orders_db import OrdersDb
from modular_monolith.modules.orders.domain import Customer
from modular_monolith.modules.users.contracts import UserProfileUpdatedIntegrationEvent, UserRegisteredIntegrationEvent


@dataclass(frozen=True)
class UpsertCustomerCommand:
    customer_id: UUID
    email: str
    first_name: str
    last_name: str
    profile_updated_at_utc: datetime
    """When the Users event that carried this profile occurred."""


class UpsertCustomerCommandHandler:
    def __init__(self, clock: Clock, db: OrdersDb) -> None:
        self._clock = clock
        self._db = db

    async def handle(self, command: UpsertCustomerCommand) -> Result[None]:
        customer = Customer.create(
            customer_id=command.customer_id,
            email=command.email,
            first_name=command.first_name,
            last_name=command.last_name,
            created_at_utc=self._clock(),
        )
        # `user-registered` and `user-profile-updated` can arrive in any order, so both go through one
        # statement that only lets a newer profile replace the stored one.
        self._db.upsert_customer_profile(customer, command.profile_updated_at_utc)
        await self._db.save_changes()
        return Result.success()


async def upsert_customer_profile(
    handler: UpsertCustomerCommandHandler, event: UserRegisteredIntegrationEvent | UserProfileUpdatedIntegrationEvent
) -> None:
    result = await handler.handle(
        UpsertCustomerCommand(
            customer_id=event.user_id,
            email=event.email,
            first_name=event.first_name,
            last_name=event.last_name,
            profile_updated_at_utc=event.occurred_on_utc,
        )
    )
    if result.is_failure:
        raise AppException("UpsertCustomerCommand", result.error)

class UserRegisteredIntegrationEventHandler:
    def __init__(self, handler: UpsertCustomerCommandHandler) -> None:
        self._handler = handler

    async def handle(self, ev: UserRegisteredIntegrationEvent) -> None:
        await upsert_customer_profile(self._handler, ev)
