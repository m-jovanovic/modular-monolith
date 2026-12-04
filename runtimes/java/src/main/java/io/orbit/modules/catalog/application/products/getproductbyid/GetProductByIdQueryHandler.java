package io.orbit.modules.catalog.application.products.getproductbyid;

import io.orbit.common.application.IQueryHandler;
import io.orbit.common.domain.Result;
import io.orbit.modules.catalog.application.abstractions.ICatalogReadQueries;
import io.orbit.modules.catalog.domain.products.ProductErrors;

public final class GetProductByIdQueryHandler implements IQueryHandler<GetProductByIdQuery, ProductResponse> {
    private final ICatalogReadQueries readQueries;

    public GetProductByIdQueryHandler(ICatalogReadQueries readQueries) {
        this.readQueries = readQueries;
    }

    @Override
    public Result<ProductResponse> handle(GetProductByIdQuery query) {
        return readQueries.findProductById(query.productId())
                .map(row -> Result.success(ProductResponse.fromRow(row)))
                .orElseGet(() -> Result.failure(ProductErrors.notFound(query.productId())));
    }
}
