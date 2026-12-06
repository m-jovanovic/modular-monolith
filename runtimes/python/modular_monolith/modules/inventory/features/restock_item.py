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
from modular_monolith.modules.inventory.database.stock_repository import StockRepository
from modular_monolith.modules.inventory.domain import InventoryErrors
from modular_monolith.modules.inventory.features.permissions import INVENTORY_MODIFY


@dataclass(frozen=True)
class RestockItemCommand:
    product_id: UUID
    quantity: int
    reference: str


class RestockItemCommandHandler:
    def __init__(self, repo: StockRepository, clock: Clock, db: ModuleDatabase) -> None:
        self._repo = repo
        self._clock = clock
        self._db = db

    async def handle(self, command: RestockItemCommand) -> Result[None]:
        err = (
            Validator()
            .not_empty_uuid("ProductId", command.product_id)
            .greater_than("Quantity", command.quantity, 0)
            .max_length("Reference", command.reference, 250)
            .build_error()
        )
        if err is not None:
            return Result.failure(err)

        item = await self._repo.get_by_product_id(command.product_id)
        if item is None:
            return Result.failure(InventoryErrors.stock_item_not_found(command.product_id))

        res = item.restock(command.quantity, command.reference, self._clock.now_utc())
        if res.is_failure:
            return Result.failure(res.error)

        self._repo.update_stock_item(item)
        self._repo.insert_movement(res.value)
        await self._db.save_changes()
        return Result.success()


class RestockRequest(BaseModel):
    model_config = ConfigDict(populate_by_name=True)
    quantity: int = 0
    reference: str | None = ""


def register_restock_item_endpoint(
    router: APIRouter, handler: Callable[[RestockItemCommand], Awaitable[Result[None]]]
) -> None:
    @router.post("/api/inventory/stock/{product_id}/restock", status_code=204)
    async def restock_item(
        product_id: UUID,
        body: RestockRequest,
        _auth: AuthContext = Depends(require_permission(INVENTORY_MODIFY)),
    ) -> Response:
        res = await handler(
            RestockItemCommand(
                product_id=product_id,
                quantity=body.quantity,
                reference=body.reference or "",
            )
        )
        if res.is_failure:
            return problem_response(res.error)
        return no_content_response()
