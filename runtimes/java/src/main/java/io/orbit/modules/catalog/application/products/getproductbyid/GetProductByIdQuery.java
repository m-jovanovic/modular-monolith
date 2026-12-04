package io.orbit.modules.catalog.application.products.getproductbyid;

import io.orbit.common.application.IQuery;
import java.util.UUID;

public record GetProductByIdQuery(UUID productId) implements IQuery<ProductResponse> {
}
