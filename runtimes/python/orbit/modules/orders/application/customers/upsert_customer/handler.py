from __future__ import annotations

from orbit.common.application import Clock
from orbit.common.domain import Result
from orbit.modules.orders.application.abstractions.unit_of_work import OrdersUnitOfWork
from orbit.modules.orders.application.customers.upsert_customer.command import UpsertCustomerCommand
from orbit.modules.orders.domain import Customer, CustomerRepository


class UpsertCustomerCommandHandler:
    def __init__(self, repo: CustomerRepository, clock: Clock, uow: OrdersUnitOfWork) -> None:
        self._repo = repo
        self._clock = clock
        self._uow = uow

    async def handle(self, command: UpsertCustomerCommand) -> Result[None]:
        existing = await self._repo.get_by_id(command.customer_id)
        if existing is None:
            created = Customer.create(
                customer_id=command.customer_id,
                email=command.email,
                first_name=command.first_name,
                last_name=command.last_name,
                created_at_utc=self._clock.now_utc(),
            )
            self._repo.insert(created)
        else:
            existing.update_name(command.first_name, command.last_name)
            self._repo.update(existing)
        await self._uow.save_changes()
        return Result.success()
