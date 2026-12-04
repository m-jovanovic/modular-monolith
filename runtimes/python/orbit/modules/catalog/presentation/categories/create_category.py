from __future__ import annotations

from fastapi import APIRouter, Depends, Response
from fastapi.responses import JSONResponse
from pydantic import BaseModel, ConfigDict

from orbit.common.application import AuthContext
from orbit.common.presentation import problem_response, require_permission
from orbit.modules.catalog.application import CatalogApplication, CreateCategoryCommand
from orbit.modules.catalog.presentation.permissions import CATALOG_MODIFY


class CreateCategoryRequest(BaseModel):
    model_config = ConfigDict(populate_by_name=True)
    slug: str = ""
    name: str = ""
    description: str | None = ""


def register_create_category_endpoint(router: APIRouter, app_service: CatalogApplication) -> None:
    @router.post("/api/catalog/categories", status_code=201)
    async def create_category(
        body: CreateCategoryRequest,
        _auth: AuthContext = Depends(require_permission(CATALOG_MODIFY)),
    ) -> Response:
        res = await app_service.create_category(
            CreateCategoryCommand(
                slug=body.slug,
                name=body.name,
                description=body.description or "",
            )
        )
        if res.is_failure:
            return problem_response(res.error)
        return JSONResponse(
            status_code=201,
            content={"categoryId": str(res.value)},
            headers={"Location": f"/api/catalog/categories/{res.value}"},
        )
