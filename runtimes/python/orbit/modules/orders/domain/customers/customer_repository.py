from __future__ import annotations

from typing import Protocol
from uuid import UUID

from orbit.modules.orders.domain.customers.customer import Customer


class CustomerRepository(Protocol):
    async def get_by_id(self, customer_id: UUID) -> Customer | None: ...
    def insert(self, customer: Customer) -> None: ...
    def update(self, customer: Customer) -> None: ...
