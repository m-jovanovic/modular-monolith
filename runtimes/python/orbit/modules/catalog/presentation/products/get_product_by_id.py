from __future__ import annotations

from uuid import UUID

from fastapi import APIRouter, Response
from fastapi.responses import JSONResponse

from orbit.common.presentation import problem_response
from orbit.modules.catalog.application import CatalogApplication
from orbit.modules.catalog.presentation.products.serializer import serialize_product


def register_get_product_by_id_endpoint(router: APIRouter, app_service: CatalogApplication) -> None:
    @router.get("/api/catalog/products/{product_id}")
    async def get_product_by_id(product_id: UUID) -> Response:
        res = await app_service.get_product_by_id(product_id)
        if res.is_failure:
            return problem_response(res.error)
        return JSONResponse(status_code=200, content=serialize_product(res.value))
