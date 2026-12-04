package io.orbit.modules.catalog.application.products.searchproducts;

import io.orbit.common.application.IQueryHandler;
import io.orbit.common.application.PagedList;
import io.orbit.common.domain.Result;
import io.orbit.modules.catalog.application.abstractions.ICatalogReadQueries;
import io.orbit.modules.catalog.application.abstractions.ProductRow;
import io.orbit.modules.catalog.application.products.getproductbyid.ProductResponse;
import java.util.List;

public final class SearchProductsQueryHandler implements IQueryHandler<SearchProductsQuery, PagedList<ProductResponse>> {
    private final ICatalogReadQueries readQueries;

    public SearchProductsQueryHandler(ICatalogReadQueries readQueries) {
        this.readQueries = readQueries;
    }

    @Override
    public Result<PagedList<ProductResponse>> handle(SearchProductsQuery q) {
        int page = Math.max(1, q.page());
        int pageSize = Math.clamp(q.pageSize(), 1, 100);
        String pattern = (q.searchTerm() == null || q.searchTerm().isBlank())
                ? null
                : "%" + q.searchTerm().trim() + "%";
        String status = (q.status() == null || q.status().isBlank()) ? null : q.status().trim();
        PagedList<ProductRow> rows = readQueries.searchProducts(pattern, q.categoryId(), status, page, pageSize);
        List<ProductResponse> items = rows.items().stream().map(ProductResponse::fromRow).toList();
        return Result.success(PagedList.of(items, rows.page(), rows.pageSize(), rows.totalCount()));
    }
}
