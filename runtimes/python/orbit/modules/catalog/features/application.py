from __future__ import annotations

from collections.abc import Awaitable, Callable
from dataclasses import dataclass
from uuid import UUID

from orbit.common.application import PagedList
from orbit.common.domain import Result
from orbit.modules.catalog.features.create_category import CreateCategoryCommand
from orbit.modules.catalog.features.create_product import CreateProductCommand
from orbit.modules.catalog.features.discontinue_product import (
    DiscontinueProductCommand,
)
from orbit.modules.catalog.features.get_categories import (
    CategoryResponse,
)
from orbit.modules.catalog.features.get_product_by_id import (
    ProductResponse,
)
from orbit.modules.catalog.features.publish_product import (
    PublishProductCommand,
)
from orbit.modules.catalog.features.search_products import SearchProductsQuery
from orbit.modules.catalog.features.update_product_details import (
    UpdateProductDetailsCommand,
)
from orbit.modules.catalog.features.update_product_price import (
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
