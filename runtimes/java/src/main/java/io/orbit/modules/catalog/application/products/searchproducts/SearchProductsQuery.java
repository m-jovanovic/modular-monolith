package io.orbit.modules.catalog.application.products.searchproducts;

import io.orbit.common.application.IQuery;
import io.orbit.common.application.PagedList;
import io.orbit.modules.catalog.application.products.getproductbyid.ProductResponse;
import java.util.UUID;

public record SearchProductsQuery(
        String searchTerm,
        UUID categoryId,
        String status,
        int page,
        int pageSize) implements IQuery<PagedList<ProductResponse>> {
}
