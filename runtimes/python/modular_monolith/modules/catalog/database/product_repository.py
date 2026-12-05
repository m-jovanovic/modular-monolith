from __future__ import annotations

from decimal import Decimal
from typing import Any
from uuid import UUID

from modular_monolith.common.infrastructure import ModuleDatabase
from modular_monolith.modules.catalog.domain import Product, ProductStatus


class ProductRepository:
    _SELECT_BY_ID = """
        SELECT id, category_id, sku, name, description, unit_price, currency, weight_grams,
               initial_stock_quantity, reorder_threshold, status, created_at_utc, updated_at_utc
        FROM catalog.products
        WHERE id = %s
    """
    _EXISTS_BY_SKU = "SELECT 1 FROM catalog.products WHERE sku = %s LIMIT 1"
    _INSERT = """
        INSERT INTO catalog.products (
            id, category_id, sku, name, description, unit_price, currency, weight_grams,
            initial_stock_quantity, reorder_threshold, status, created_at_utc, updated_at_utc
        )
        VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s)
    """
    _UPDATE = """
        UPDATE catalog.products
        SET name = %s,
            description = %s,
            unit_price = %s,
            weight_grams = %s,
            status = %s,
            updated_at_utc = %s
        WHERE id = %s
    """

    def __init__(self, module_db: ModuleDatabase) -> None:
        self._db = module_db

    async def get_by_id(self, product_id: UUID) -> Product | None:
        scope = self._db.require_scope()
        async with scope.conn.cursor() as cur:
            await cur.execute(self._SELECT_BY_ID, (product_id,))
            row = await cur.fetchone()
        if row is None:
            return None
        prod = Product(
            product_id=row["id"],
            category_id=row["category_id"],
            sku=row["sku"],
            name=row["name"],
            description=row["description"],
            unit_price=Decimal(str(row["unit_price"])),
            currency=row["currency"],
            weight_grams=int(row["weight_grams"]),
            initial_stock_quantity=int(row["initial_stock_quantity"]),
            reorder_threshold=int(row["reorder_threshold"]),
            status=ProductStatus(row["status"]),
            created_at_utc=row["created_at_utc"],
            updated_at_utc=row["updated_at_utc"],
        )
        scope.track(prod)
        return prod

    async def exists_by_sku(self, sku: str) -> bool:
        scope = self._db.require_scope()
        async with scope.conn.cursor() as cur:
            await cur.execute(self._EXISTS_BY_SKU, (sku,))
            return await cur.fetchone() is not None

    def insert(self, product: Product) -> None:
        scope = self._db.require_scope()
        scope.track(product)

        async def _op(conn: Any) -> None:
            async with conn.cursor() as cur:
                await cur.execute(
                    self._INSERT,
                    (
                        product.id,
                        product.category_id,
                        product.sku,
                        product.name,
                        product.description,
                        product.unit_price,
                        product.currency,
                        product.weight_grams,
                        product.initial_stock_quantity,
                        product.reorder_threshold,
                        str(product.status),
                        product.created_at_utc,
                        product.updated_at_utc,
                    ),
                )

        scope.stage(_op)

    def update(self, product: Product) -> None:
        scope = self._db.require_scope()
        scope.track(product)

        async def _op(conn: Any) -> None:
            async with conn.cursor() as cur:
                await cur.execute(
                    self._UPDATE,
                    (
                        product.name,
                        product.description,
                        product.unit_price,
                        product.weight_grams,
                        str(product.status),
                        product.updated_at_utc,
                        product.id,
                    ),
                )

        scope.stage(_op)
