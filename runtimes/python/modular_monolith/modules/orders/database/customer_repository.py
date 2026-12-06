from __future__ import annotations

from typing import Any
from uuid import UUID

from modular_monolith.common.infrastructure import ModuleDatabase
from modular_monolith.modules.orders.domain import Customer


class CustomerRepository:
    _SELECT = "SELECT id, email, first_name, last_name, created_at_utc FROM orders.customers WHERE id = %s"
    _INSERT = """
        INSERT INTO orders.customers (id, email, first_name, last_name, created_at_utc)
        VALUES (%s, %s, %s, %s, %s)
        ON CONFLICT (id) DO UPDATE
        SET email = EXCLUDED.email,
            first_name = EXCLUDED.first_name,
            last_name = EXCLUDED.last_name
    """
    _UPDATE = "UPDATE orders.customers SET first_name = %s, last_name = %s WHERE id = %s"

    def __init__(self, module_db: ModuleDatabase) -> None:
        self._db = module_db

    async def get_by_id(self, customer_id: UUID) -> Customer | None:
        scope = self._db.require_scope()
        async with scope.conn.cursor() as cur:
            await cur.execute(self._SELECT, (customer_id,))
            row = await cur.fetchone()
        if row is None:
            return None
        c = Customer(
            customer_id=row["id"],
            email=row["email"],
            first_name=row["first_name"],
            last_name=row["last_name"],
            created_at_utc=row["created_at_utc"],
        )
        scope.track(c)
        return c

    def insert(self, customer: Customer) -> None:
        scope = self._db.require_scope()
        scope.track(customer)

        async def _op(conn: Any) -> None:
            async with conn.cursor() as cur:
                await cur.execute(
                    self._INSERT,
                    (
                        customer.id,
                        customer.email,
                        customer.first_name,
                        customer.last_name,
                        customer.created_at_utc,
                    ),
                )

        scope.stage(_op)

    def update(self, customer: Customer) -> None:
        scope = self._db.require_scope()
        scope.track(customer)

        async def _op(conn: Any) -> None:
            async with conn.cursor() as cur:
                await cur.execute(self._UPDATE, (customer.first_name, customer.last_name, customer.id))

        scope.stage(_op)
