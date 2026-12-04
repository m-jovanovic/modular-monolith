from __future__ import annotations

from decimal import Decimal

from orbit.common.application import Clock, Validator
from orbit.common.domain import Result
from orbit.modules.catalog.application.abstractions.unit_of_work import CatalogUnitOfWork
from orbit.modules.catalog.application.products.update_product_price.command import UpdateProductPriceCommand
from orbit.modules.catalog.domain import CatalogErrors, ProductRepository


class UpdateProductPriceCommandHandler:
    def __init__(self, repo: ProductRepository, clock: Clock, uow: CatalogUnitOfWork) -> None:
        self._repo = repo
        self._clock = clock
        self._uow = uow

    async def handle(self, command: UpdateProductPriceCommand) -> Result[None]:
        err = (
            Validator()
            .not_empty_uuid("ProductId", command.product_id)
            .greater_than("UnitPrice", command.unit_price, Decimal("0"))
            .build_error()
        )
        if err is not None:
            return Result.failure(err)

        product = await self._repo.get_by_id(command.product_id)
        if product is None:
            return Result.failure(CatalogErrors.product_not_found(command.product_id))

        res = product.update_price(command.unit_price, self._clock.now_utc())
        if res.is_failure:
            return res

        self._repo.update(product)
        await self._uow.save_changes()
        return Result.success()
