from __future__ import annotations

from orbit.modules.catalog.application.products.create_product import (
    CreateProductCommand,
    CreateProductCommandHandler,
)
from orbit.modules.catalog.application.products.discontinue_product import (
    DiscontinueProductCommand,
    DiscontinueProductCommandHandler,
    ProductDiscontinuedDomainEventHandler,
)
from orbit.modules.catalog.application.products.get_product_by_id import (
    GetProductByIdQuery,
    GetProductByIdQueryHandler,
    ProductResponse,
)
from orbit.modules.catalog.application.products.publish_product import (
    ProductPublishedDomainEventHandler,
    PublishProductCommand,
    PublishProductCommandHandler,
)
from orbit.modules.catalog.application.products.search_products import (
    SearchProductsQuery,
    SearchProductsQueryHandler,
)
from orbit.modules.catalog.application.products.update_product_details import (
    UpdateProductDetailsCommand,
    UpdateProductDetailsCommandHandler,
)
from orbit.modules.catalog.application.products.update_product_price import (
    ProductPriceUpdatedDomainEventHandler,
    UpdateProductPriceCommand,
    UpdateProductPriceCommandHandler,
)

__all__ = [
    "CreateProductCommand",
    "CreateProductCommandHandler",
    "DiscontinueProductCommand",
    "DiscontinueProductCommandHandler",
    "GetProductByIdQuery",
    "GetProductByIdQueryHandler",
    "ProductDiscontinuedDomainEventHandler",
    "ProductPriceUpdatedDomainEventHandler",
    "ProductPublishedDomainEventHandler",
    "ProductResponse",
    "PublishProductCommand",
    "PublishProductCommandHandler",
    "SearchProductsQuery",
    "SearchProductsQueryHandler",
    "UpdateProductDetailsCommand",
    "UpdateProductDetailsCommandHandler",
    "UpdateProductPriceCommand",
    "UpdateProductPriceCommandHandler",
]
