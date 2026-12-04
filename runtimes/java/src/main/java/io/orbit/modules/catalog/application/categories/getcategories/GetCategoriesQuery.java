package io.orbit.modules.catalog.application.categories.getcategories;

import io.orbit.common.application.IQuery;
import java.util.List;

public record GetCategoriesQuery() implements IQuery<List<CategoryResponse>> {
}
