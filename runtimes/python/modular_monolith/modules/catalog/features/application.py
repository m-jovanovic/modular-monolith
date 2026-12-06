from __future__ import annotations

from collections.abc import Awaitable, Callable
from dataclasses import dataclass
from uuid import UUID

from modular_monolith.common.application import PagedList
from modular_monolith.common.domain import Result
from modular_monolith.modules.catalog.features.create_category import CreateCategoryCommand
from modular_monolith.modules.catalog.features.create_product import CreateProductCommand
from modular_monolith.modules.catalog.features.discontinue_product import (
    DiscontinueProductCommand,
)
from modular_monolith.modules.catalog.features.get_categories import (
    CategoryResponse,
)
from modular_monolith.modules.catalog.features.get_product_by_id import (
    ProductResponse,
)
from modular_monolith.modules.catalog.features.publish_product import (
    PublishProductCommand,
)
from modular_monolith.modules.catalog.features.search_products import SearchProductsQuery
from modular_monolith.modules.catalog.features.update_product_details import (
    UpdateProductDetailsCommand,
)
from modular_monolith.modules.catalog.features.update_product_price import (
    UpdateProductPriceCommand,
)


@dataclass(frozen=True)
class CatalogApplication:
    create_category: Callable[[CreateCategoryCommand], Awaitable[Result[UUID]]]
    get_categories: Callable[[], Awaitable[Result[list[CategoryResponse]]]]
    create_product: Callable[[CreateProductCommand], Awaitable[Result[UUID]]]
    publish_product: Callable[[PublishProductCommand], Awaitable[Result[None]]]
    update_product_details: Callable[[UpdateProductDetailsCommand], Awaitable[Result[None]]]
    update_product_price: Callable[[UpdateProductPriceCommand], Awaitable[Result[None]]]
    discontinue_product: Callable[[DiscontinueProductCommand], Awaitable[Result[None]]]
    get_product_by_id: Callable[[UUID], Awaitable[Result[ProductResponse]]]
    search_products: Callable[[SearchProductsQuery], Awaitable[Result[PagedList[ProductResponse]]]]
