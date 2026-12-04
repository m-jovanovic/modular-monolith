from __future__ import annotations

from orbit.common.application import DbQueryExecutor, PagedList
from orbit.common.domain import Result
from orbit.modules.catalog.application.products.get_product_by_id.response import ProductResponse, map_product_row
from orbit.modules.catalog.application.products.search_products.query import SearchProductsQuery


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

    def __init__(self, db: DbQueryExecutor) -> None:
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
