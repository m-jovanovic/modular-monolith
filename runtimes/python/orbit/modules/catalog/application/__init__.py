from __future__ import annotations

from collections.abc import Awaitable, Callable
from dataclasses import dataclass
from uuid import UUID

from orbit.common.application import PagedList
from orbit.common.domain import Result
from orbit.modules.catalog.application.abstractions import CatalogPublicApiService, CatalogUnitOfWork
from orbit.modules.catalog.application.categories import (
    CategoryResponse,
    CreateCategoryCommand,
    CreateCategoryCommandHandler,
    GetCategoriesQuery,
    GetCategoriesQueryHandler,
)
from orbit.modules.catalog.application.products import (
    CreateProductCommand,
    CreateProductCommandHandler,
    DiscontinueProductCommand,
    DiscontinueProductCommandHandler,
    GetProductByIdQuery,
    GetProductByIdQueryHandler,
    ProductDiscontinuedDomainEventHandler,
    ProductPriceUpdatedDomainEventHandler,
    ProductPublishedDomainEventHandler,
    ProductResponse,
    PublishProductCommand,
    PublishProductCommandHandler,
    SearchProductsQuery,
    SearchProductsQueryHandler,
    UpdateProductDetailsCommand,
    UpdateProductDetailsCommandHandler,
    UpdateProductPriceCommand,
    UpdateProductPriceCommandHandler,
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


__all__ = [
    "CatalogApplication",
    "CatalogPublicApiService",
    "CatalogUnitOfWork",
    "CategoryResponse",
    "CreateCategoryCommand",
    "CreateCategoryCommandHandler",
    "CreateProductCommand",
    "CreateProductCommandHandler",
    "DiscontinueProductCommand",
    "DiscontinueProductCommandHandler",
    "GetCategoriesQuery",
    "GetCategoriesQueryHandler",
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
