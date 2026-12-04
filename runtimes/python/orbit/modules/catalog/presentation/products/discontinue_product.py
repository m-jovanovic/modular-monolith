from __future__ import annotations

from uuid import UUID

from fastapi import APIRouter, Depends, Response

from orbit.common.application import AuthContext
from orbit.common.presentation import no_content_response, problem_response, require_permission
from orbit.modules.catalog.application import CatalogApplication, DiscontinueProductCommand
from orbit.modules.catalog.presentation.permissions import CATALOG_MODIFY


def register_discontinue_product_endpoint(router: APIRouter, app_service: CatalogApplication) -> None:
    @router.post("/api/catalog/products/{product_id}/discontinue", status_code=204)
    async def discontinue_product(
        product_id: UUID,
        _auth: AuthContext = Depends(require_permission(CATALOG_MODIFY)),
    ) -> Response:
        res = await app_service.discontinue_product(DiscontinueProductCommand(product_id=product_id))
        if res.is_failure:
            return problem_response(res.error)
        return no_content_response()
