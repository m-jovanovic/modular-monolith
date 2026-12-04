from __future__ import annotations

from decimal import Decimal
from uuid import UUID

from fastapi import APIRouter, Depends, Response
from pydantic import BaseModel, ConfigDict

from orbit.common.application import AuthContext
from orbit.common.presentation import no_content_response, problem_response, require_permission
from orbit.modules.catalog.application import CatalogApplication, UpdateProductPriceCommand
from orbit.modules.catalog.presentation.permissions import CATALOG_MODIFY


class UpdateProductPriceRequest(BaseModel):
    model_config = ConfigDict(populate_by_name=True)
    unitPrice: Decimal = Decimal("0")


def register_update_product_price_endpoint(router: APIRouter, app_service: CatalogApplication) -> None:
    @router.put("/api/catalog/products/{product_id}/price", status_code=204)
    async def update_product_price(
        product_id: UUID,
        body: UpdateProductPriceRequest,
        _auth: AuthContext = Depends(require_permission(CATALOG_MODIFY)),
    ) -> Response:
        res = await app_service.update_product_price(
            UpdateProductPriceCommand(product_id=product_id, unit_price=body.unitPrice)
        )
        if res.is_failure:
            return problem_response(res.error)
        return no_content_response()
