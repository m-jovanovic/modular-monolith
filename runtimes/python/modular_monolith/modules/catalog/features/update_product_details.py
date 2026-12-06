from __future__ import annotations

from collections.abc import Awaitable, Callable
from dataclasses import dataclass
from uuid import UUID

from fastapi import APIRouter, Depends, Response
from pydantic import BaseModel, ConfigDict

from modular_monolith.common.application import AuthContext, Clock, Validator
from modular_monolith.common.domain import Result
from modular_monolith.common.infrastructure import ModuleDatabase
from modular_monolith.common.presentation import no_content_response, problem_response, require_permission
from modular_monolith.modules.catalog.database.product_repository import ProductRepository
from modular_monolith.modules.catalog.domain import CatalogErrors
from modular_monolith.modules.catalog.features.permissions import CATALOG_MODIFY


@dataclass(frozen=True)
class UpdateProductDetailsCommand:
    product_id: UUID
    name: str
    description: str
    weight_grams: int


class UpdateProductDetailsCommandHandler:
    def __init__(self, repo: ProductRepository, clock: Clock, db: ModuleDatabase) -> None:
        self._repo = repo
        self._clock = clock
        self._db = db

    async def handle(self, command: UpdateProductDetailsCommand) -> Result[None]:
        err = (
            Validator()
            .not_empty_uuid("ProductId", command.product_id)
            .not_empty("Name", command.name)
            .max_length("Name", command.name, 200)
            .max_length("Description", command.description, 2000)
            .greater_than("WeightGrams", command.weight_grams, 0)
            .build_error()
        )
        if err is not None:
            return Result.failure(err)

        product = await self._repo.get_by_id(command.product_id)
        if product is None:
            return Result.failure(CatalogErrors.product_not_found(command.product_id))

        res = product.update_details(command.name, command.description, command.weight_grams, self._clock.now_utc())
        if res.is_failure:
            return res

        self._repo.update(product)
        await self._db.save_changes()
        return Result.success()


class UpdateProductDetailsRequest(BaseModel):
    model_config = ConfigDict(populate_by_name=True)
    name: str = ""
    description: str | None = ""
    weightGrams: int = 0


def register_update_product_details_endpoint(
    router: APIRouter, handler: Callable[[UpdateProductDetailsCommand], Awaitable[Result[None]]]
) -> None:
    @router.put("/api/catalog/products/{product_id}", status_code=204)
    async def update_product_details(
        product_id: UUID,
        body: UpdateProductDetailsRequest,
        _auth: AuthContext = Depends(require_permission(CATALOG_MODIFY)),
    ) -> Response:
        res = await handler(
            UpdateProductDetailsCommand(
                product_id=product_id,
                name=body.name,
                description=body.description or "",
                weight_grams=body.weightGrams,
            )
        )
        if res.is_failure:
            return problem_response(res.error)
        return no_content_response()
