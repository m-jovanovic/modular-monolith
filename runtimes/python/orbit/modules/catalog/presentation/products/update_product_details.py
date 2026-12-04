from __future__ import annotations

from uuid import UUID

from fastapi import APIRouter, Depends, Response
from pydantic import BaseModel, ConfigDict

from orbit.common.application import AuthContext
from orbit.common.presentation import no_content_response, problem_response, require_permission
from orbit.modules.catalog.application import CatalogApplication, UpdateProductDetailsCommand
from orbit.modules.catalog.presentation.permissions import CATALOG_MODIFY


class UpdateProductDetailsRequest(BaseModel):
    model_config = ConfigDict(populate_by_name=True)
    name: str = ""
    description: str | None = ""
    weightGrams: int = 0


def register_update_product_details_endpoint(router: APIRouter, app_service: CatalogApplication) -> None:
    @router.put("/api/catalog/products/{product_id}", status_code=204)
    async def update_product_details(
        product_id: UUID,
        body: UpdateProductDetailsRequest,
        _auth: AuthContext = Depends(require_permission(CATALOG_MODIFY)),
    ) -> Response:
        res = await app_service.update_product_details(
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
