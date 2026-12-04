from __future__ import annotations

from orbit.modules.catalog.presentation.products.create_product import (
    CreateProductRequest,
    register_create_product_endpoint,
)
from orbit.modules.catalog.presentation.products.discontinue_product import register_discontinue_product_endpoint
from orbit.modules.catalog.presentation.products.get_product_by_id import register_get_product_by_id_endpoint
from orbit.modules.catalog.presentation.products.publish_product import register_publish_product_endpoint
from orbit.modules.catalog.presentation.products.search_products import register_search_products_endpoint
from orbit.modules.catalog.presentation.products.serializer import serialize_product
from orbit.modules.catalog.presentation.products.update_product_details import (
    UpdateProductDetailsRequest,
    register_update_product_details_endpoint,
)
from orbit.modules.catalog.presentation.products.update_product_price import (
    UpdateProductPriceRequest,
    register_update_product_price_endpoint,
)

__all__ = [
    "CreateProductRequest",
    "UpdateProductDetailsRequest",
    "UpdateProductPriceRequest",
    "register_create_product_endpoint",
    "register_discontinue_product_endpoint",
    "register_get_product_by_id_endpoint",
    "register_publish_product_endpoint",
    "register_search_products_endpoint",
    "register_update_product_details_endpoint",
    "register_update_product_price_endpoint",
    "serialize_product",
]
