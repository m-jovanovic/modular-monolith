from __future__ import annotations

from fastapi import APIRouter

from orbit.modules.catalog.application import CatalogApplication
from orbit.modules.catalog.presentation.categories import (
    CreateCategoryRequest,
    register_create_category_endpoint,
    register_get_categories_endpoint,
)
from orbit.modules.catalog.presentation.products import (
    CreateProductRequest,
    UpdateProductDetailsRequest,
    UpdateProductPriceRequest,
    register_create_product_endpoint,
    register_discontinue_product_endpoint,
    register_get_product_by_id_endpoint,
    register_publish_product_endpoint,
    register_search_products_endpoint,
    register_update_product_details_endpoint,
    register_update_product_price_endpoint,
)


def create_catalog_router(app_service: CatalogApplication) -> APIRouter:
    router = APIRouter(tags=["Catalog"])
    register_get_categories_endpoint(router, app_service)
    register_create_category_endpoint(router, app_service)
    register_search_products_endpoint(router, app_service)
    register_get_product_by_id_endpoint(router, app_service)
    register_create_product_endpoint(router, app_service)
    register_publish_product_endpoint(router, app_service)
    register_update_product_details_endpoint(router, app_service)
    register_update_product_price_endpoint(router, app_service)
    register_discontinue_product_endpoint(router, app_service)
    return router


__all__ = [
    "CreateCategoryRequest",
    "CreateProductRequest",
    "UpdateProductDetailsRequest",
    "UpdateProductPriceRequest",
    "create_catalog_router",
]
