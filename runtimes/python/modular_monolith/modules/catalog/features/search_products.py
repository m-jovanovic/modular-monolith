from __future__ import annotations

from collections.abc import Awaitable, Callable
from dataclasses import dataclass
from uuid import UUID

from fastapi import APIRouter, Response
from fastapi.responses import JSONResponse

from modular_monolith.common.database import PostgresQueryExecutor
from modular_monolith.common.domain import Result
from modular_monolith.common.kernel import PagedList
from modular_monolith.common.web import problem_response
from modular_monolith.modules.catalog.features.get_product_by_id import (
    ProductResponse,
    map_product_row,
    serialize_product,
)


@dataclass(frozen=True)
class SearchProductsQuery:
    search_term: str | None = None
    category_id: UUID | None = None
    status: str | None = None
    page: int = 1
    page_size: int = 25


class SearchProductsQueryHandler:
    _COUNT_SQL = """
        SELECT COUNT(*)::int AS cnt
        FROM catalog.products p
        WHERE (%s::uuid IS NULL OR p.category_id = %s::uuid)
          AND (%s::text IS NULL OR p.status = %s::text)
          AND (%s::text IS NULL OR p.name ILIKE %s::text OR p.sku ILIKE %s::text)
    """
    _ITEMS_SQL = """
        SELECT
            p.id,
            p.category_id,
            c.name AS category_name,
            p.sku,
            p.name,
            p.description,
            p.unit_price,
            p.currency,
            p.weight_grams,
            p.initial_stock_quantity,
            p.reorder_threshold,
            p.status,
            p.created_at_utc,
            p.updated_at_utc
        FROM catalog.products p
        JOIN catalog.categories c ON c.id = p.category_id
        WHERE (%s::uuid IS NULL OR p.category_id = %s::uuid)
          AND (%s::text IS NULL OR p.status = %s::text)
          AND (%s::text IS NULL OR p.name ILIKE %s::text OR p.sku ILIKE %s::text)
        ORDER BY p.created_at_utc DESC
        LIMIT %s OFFSET %s
    """

    def __init__(self, db: PostgresQueryExecutor) -> None:
        self._db = db

    async def handle(self, query: SearchProductsQuery) -> Result[PagedList[ProductResponse]]:
        page = max(1, query.page)
        page_size = min(100, max(1, query.page_size))
        offset = (page - 1) * page_size

        status = query.status.strip() if query.status and query.status.strip() else None
        pattern = f"%{query.search_term.strip()}%" if query.search_term and query.search_term.strip() else None
        filter_params = (
            query.category_id,
            query.category_id,
            status,
            status,
            pattern,
            pattern,
            pattern,
        )
        total = int(await self._db.fetch_val(self._COUNT_SQL, filter_params) or 0)
        rows = await self._db.fetch_all(self._ITEMS_SQL, (*filter_params, page_size, offset))
        items = [map_product_row(r) for r in rows]
        return Result.success(PagedList(items=items, page=page, page_size=page_size, total_count=total))


def register_search_products_endpoint(
    router: APIRouter, handler: Callable[[SearchProductsQuery], Awaitable[Result[PagedList[ProductResponse]]]]
) -> None:
    @router.get("/api/catalog/products")
    async def search_products(
        search: str | None = None,
        categoryId: UUID | None = None,
        status: str | None = None,
        page: int = 1,
        pageSize: int = 25,
    ) -> Response:
        res = await handler(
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
