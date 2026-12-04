from __future__ import annotations

from uuid import UUID

from fastapi import APIRouter, Response
from fastapi.responses import JSONResponse

from orbit.common.presentation import problem_response
from orbit.modules.catalog.application import CatalogApplication, SearchProductsQuery
from orbit.modules.catalog.presentation.products.serializer import serialize_product


def register_search_products_endpoint(router: APIRouter, app_service: CatalogApplication) -> None:
    @router.get("/api/catalog/products")
    async def search_products(
        search: str | None = None,
        categoryId: UUID | None = None,
        status: str | None = None,
        page: int = 1,
        pageSize: int = 25,
    ) -> Response:
        res = await app_service.search_products(
            SearchProductsQuery(
                search_term=search,
                category_id=categoryId,
                status=status,
                page=page,
                page_size=pageSize,
            )
        )
        if res.is_failure:
            return problem_response(res.error)
        paged = res.value
        return JSONResponse(
            status_code=200,
            content={
                "items": [serialize_product(p) for p in paged.items],
                "page": paged.page,
                "pageSize": paged.page_size,
                "totalCount": paged.total_count,
                "hasNextPage": paged.has_next_page,
                "hasPreviousPage": paged.has_previous_page,
            },
        )
