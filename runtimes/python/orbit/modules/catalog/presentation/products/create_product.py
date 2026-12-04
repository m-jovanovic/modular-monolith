from __future__ import annotations

from decimal import Decimal
from uuid import UUID

from fastapi import APIRouter, Depends, Response
from fastapi.responses import JSONResponse
from pydantic import BaseModel, ConfigDict

from orbit.common.application import AuthContext
from orbit.common.presentation import problem_response, require_permission
from orbit.modules.catalog.application import CatalogApplication, CreateProductCommand
from orbit.modules.catalog.presentation.permissions import CATALOG_MODIFY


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


def register_create_product_endpoint(router: APIRouter, app_service: CatalogApplication) -> None:
    @router.post("/api/catalog/products", status_code=201)
    async def create_product(
        body: CreateProductRequest,
        _auth: AuthContext = Depends(require_permission(CATALOG_MODIFY)),
    ) -> Response:
        res = await app_service.create_product(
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
