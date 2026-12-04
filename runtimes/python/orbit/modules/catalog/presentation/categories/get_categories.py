from __future__ import annotations

from fastapi import APIRouter, Response
from fastapi.responses import JSONResponse

from orbit.common.presentation import problem_response
from orbit.modules.catalog.application import CatalogApplication
from orbit.modules.catalog.presentation.categories.serializer import serialize_category


def register_get_categories_endpoint(router: APIRouter, app_service: CatalogApplication) -> None:
    @router.get("/api/catalog/categories")
    async def get_categories() -> Response:
        res = await app_service.get_categories()
        if res.is_failure:
            return problem_response(res.error)
        return JSONResponse(status_code=200, content=[serialize_category(c) for c in res.value])
