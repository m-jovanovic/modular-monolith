from __future__ import annotations

from collections.abc import Awaitable, Callable
from dataclasses import dataclass
from decimal import Decimal
from uuid import UUID

from fastapi import APIRouter, Depends, Response
from fastapi.responses import JSONResponse
from pydantic import BaseModel, ConfigDict

from modular_monolith.common.application import AuthContext, Clock, Validator
from modular_monolith.common.domain import Result
from modular_monolith.common.infrastructure import ModuleDatabase
from modular_monolith.common.presentation import problem_response, require_permission
from modular_monolith.modules.catalog.database.category_repository import CategoryRepository
from modular_monolith.modules.catalog.database.product_repository import ProductRepository
from modular_monolith.modules.catalog.domain import CatalogErrors, Product
from modular_monolith.modules.catalog.features.permissions import CATALOG_MODIFY
from modular_monolith.modules.catalog.features.validation import SLUG_SKU_RE


@dataclass(frozen=True)
class CreateProductCommand:
    category_id: UUID
    sku: str
    name: str
    description: str
    unit_price: Decimal
    currency: str
    weight_grams: int
    initial_stock_quantity: int
    reorder_threshold: int
    publish_immediately: bool


class CreateProductCommandHandler:
    def __init__(
        self,
        cat_repo: CategoryRepository,
        prod_repo: ProductRepository,
        clock: Clock,
        db: ModuleDatabase,
    ) -> None:
        self._cat_repo = cat_repo
        self._prod_repo = prod_repo
        self._clock = clock
        self._db = db

    async def handle(self, command: CreateProductCommand) -> Result[UUID]:
        err = (
            Validator()
            .not_empty_uuid("CategoryId", command.category_id)
            .not_empty("Sku", command.sku)
            .max_length("Sku", command.sku, 40)
            .matches("Sku", command.sku, SLUG_SKU_RE)
            .not_empty("Name", command.name)
            .max_length("Name", command.name, 200)
            .max_length("Description", command.description, 2000)
            .greater_than("UnitPrice", command.unit_price, Decimal("0"))
            .not_empty("Currency", command.currency)
            .exact_length("Currency", command.currency, 3)
            .greater_than("WeightGrams", command.weight_grams, 0)
            .greater_than_or_equal("InitialStockQuantity", command.initial_stock_quantity, 0)
            .greater_than_or_equal("ReorderThreshold", command.reorder_threshold, 0)
            .build_error()
        )
        if err is not None:
            return Result.failure(err)

        category = await self._cat_repo.get_by_id(command.category_id)
        if category is None:
            return Result.failure(CatalogErrors.category_not_found(command.category_id))

        normalized_sku = command.sku.strip().upper()
        if await self._prod_repo.exists_by_sku(normalized_sku):
            return Result.failure(CatalogErrors.duplicate_sku(normalized_sku))

        now = self._clock.now_utc()
        draft_res = Product.create_draft(
            category_id=command.category_id,
            sku=normalized_sku,
            name=command.name,
            description=command.description,
            unit_price=command.unit_price,
            currency=command.currency,
            weight_grams=command.weight_grams,
            initial_stock_quantity=command.initial_stock_quantity,
            reorder_threshold=command.reorder_threshold,
            created_at_utc=now,
        )
        if draft_res.is_failure:
            return Result.failure(draft_res.error)

        product = draft_res.value
        if command.publish_immediately:
            pub_res = product.publish(now)
            if pub_res.is_failure:
                return Result.failure(pub_res.error)

        self._prod_repo.insert(product)
        await self._db.save_changes()
        return Result.success(product.id)


class CreateProductRequest(BaseModel):
    model_config = ConfigDict(populate_by_name=True)
    categoryId: UUID
    sku: str = ""
    name: str = ""
    description: str | None = ""
    unitPrice: Decimal = Decimal("0")
    currency: str | None = "USD"
    weightGrams: int = 0
    initialStockQuantity: int = 0
    reorderThreshold: int = 5
    publishImmediately: bool = True


def register_create_product_endpoint(
    router: APIRouter, handler: Callable[[CreateProductCommand], Awaitable[Result[UUID]]]
) -> None:
    @router.post("/api/catalog/products", status_code=201)
    async def create_product(
        body: CreateProductRequest,
        _auth: AuthContext = Depends(require_permission(CATALOG_MODIFY)),
    ) -> Response:
        res = await handler(
            CreateProductCommand(
                category_id=body.categoryId,
                sku=body.sku,
                name=body.name,
                description=body.description or "",
                unit_price=body.unitPrice,
                currency=body.currency or "USD",
                weight_grams=body.weightGrams,
                initial_stock_quantity=body.initialStockQuantity,
                reorder_threshold=body.reorderThreshold,
                publish_immediately=body.publishImmediately,
            )
        )
        if res.is_failure:
            return problem_response(res.error)
        return JSONResponse(
            status_code=201,
            content={"productId": str(res.value)},
            headers={"Location": f"/api/catalog/products/{res.value}"},
        )
