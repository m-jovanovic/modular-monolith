from __future__ import annotations

from decimal import Decimal
from uuid import UUID

from orbit.common.application import Clock, Validator
from orbit.common.domain import Result
from orbit.modules.catalog.application.abstractions.unit_of_work import CatalogUnitOfWork
from orbit.modules.catalog.application.abstractions.validation import SLUG_SKU_RE
from orbit.modules.catalog.application.products.create_product.command import CreateProductCommand
from orbit.modules.catalog.domain import CatalogErrors, CategoryRepository, Product, ProductRepository


class CreateProductCommandHandler:
    def __init__(
        self,
        cat_repo: CategoryRepository,
        prod_repo: ProductRepository,
        clock: Clock,
        uow: CatalogUnitOfWork,
    ) -> None:
        self._cat_repo = cat_repo
        self._prod_repo = prod_repo
        self._clock = clock
        self._uow = uow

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
        await self._uow.save_changes()
        return Result.success(product.id)
