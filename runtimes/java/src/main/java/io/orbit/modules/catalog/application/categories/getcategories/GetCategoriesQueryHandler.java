package io.orbit.modules.catalog.application.categories.getcategories;

import io.orbit.common.application.IQueryHandler;
import io.orbit.common.domain.Result;
import io.orbit.modules.catalog.application.abstractions.ICatalogReadQueries;
import java.util.List;

public final class GetCategoriesQueryHandler implements IQueryHandler<GetCategoriesQuery, List<CategoryResponse>> {
    private final ICatalogReadQueries readQueries;

    public GetCategoriesQueryHandler(ICatalogReadQueries readQueries) {
        this.readQueries = readQueries;
    }

    @Override
    public Result<List<CategoryResponse>> handle(GetCategoriesQuery query) {
        return Result.success(readQueries.findAllCategories().stream().map(CategoryResponse::fromRow).toList());
    }
}
