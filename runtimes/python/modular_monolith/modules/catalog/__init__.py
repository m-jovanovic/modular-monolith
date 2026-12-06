from __future__ import annotations

from datetime import datetime
from decimal import Decimal
from typing import Any
from uuid import UUID

from fastapi import APIRouter

from modular_monolith.common.application import Clock, DbQueryExecutor, EventBus
from modular_monolith.common.infrastructure import ModuleDatabase
from modular_monolith.modules.catalog.contracts import CatalogPublicApi
from modular_monolith.modules.catalog.database.category_repository import CategoryRepository
from modular_monolith.modules.catalog.database.inbox_sql import CATALOG_INBOX_SQL
from modular_monolith.modules.catalog.database.migrations import apply_catalog_migrations
from modular_monolith.modules.catalog.database.outbox_sql import CATALOG_OUTBOX_SQL
from modular_monolith.modules.catalog.database.product_repository import ProductRepository
from modular_monolith.modules.catalog.database.schema import CATALOG_SCHEMA
from modular_monolith.modules.catalog.domain import (
    ProductDiscontinuedDomainEvent,
    ProductPriceUpdatedDomainEvent,
    ProductPublishedDomainEvent,
)
from modular_monolith.modules.catalog.features.application import CatalogApplication
from modular_monolith.modules.catalog.features.catalog_public_api_service import CatalogPublicApiService
from modular_monolith.modules.catalog.features.create_category import (
    CreateCategoryCommand,
    CreateCategoryCommandHandler,
    register_create_category_endpoint,
)
from modular_monolith.modules.catalog.features.create_product import (
    CreateProductCommand,
    CreateProductCommandHandler,
    register_create_product_endpoint,
)
from modular_monolith.modules.catalog.features.discontinue_product import (
    DiscontinueProductCommandHandler,
    ProductDiscontinuedDomainEventHandler,
    register_discontinue_product_endpoint,
)
from modular_monolith.modules.catalog.features.get_categories import (
    GetCategoriesQueryHandler,
    register_get_categories_endpoint,
)
from modular_monolith.modules.catalog.features.get_product_by_id import (
    GetProductByIdQueryHandler,
    register_get_product_by_id_endpoint,
)
from modular_monolith.modules.catalog.features.publish_product import (
    ProductPublishedDomainEventHandler,
    PublishProductCommandHandler,
    register_publish_product_endpoint,
)
from modular_monolith.modules.catalog.features.search_products import (
    SearchProductsQueryHandler,
    register_search_products_endpoint,
)
from modular_monolith.modules.catalog.features.update_product_details import (
    UpdateProductDetailsCommandHandler,
    register_update_product_details_endpoint,
)
from modular_monolith.modules.catalog.features.update_product_price import (
    ProductPriceUpdatedDomainEventHandler,
    UpdateProductPriceCommandHandler,
    register_update_product_price_endpoint,
)


def create_catalog_router(app_service: CatalogApplication) -> APIRouter:
    router = APIRouter(tags=["Catalog"])
    register_get_categories_endpoint(router, app_service.get_categories)
    register_create_category_endpoint(router, app_service.create_category)
    register_search_products_endpoint(router, app_service.search_products)
    register_get_product_by_id_endpoint(router, app_service.get_product_by_id)
    register_create_product_endpoint(router, app_service.create_product)
    register_publish_product_endpoint(router, app_service.publish_product)
    register_update_product_details_endpoint(router, app_service.update_product_details)
    register_update_product_price_endpoint(router, app_service.update_product_price)
    register_discontinue_product_endpoint(router, app_service.discontinue_product)
    return router


def build_catalog_module(
    pool: Any,
    query_executor: DbQueryExecutor,
    event_bus: EventBus,
    clock: Clock,
) -> tuple[CatalogApplication, ModuleDatabase, CatalogPublicApi]:
    module_db = ModuleDatabase(
        pool=pool,
        module_name="Catalog",
        schema_name=CATALOG_SCHEMA,
        db_context_name="CatalogDbContext",
        outbox_sql=CATALOG_OUTBOX_SQL,
        inbox_sql=CATALOG_INBOX_SQL,
    )
    cat_repo = CategoryRepository(module_db)
    prod_repo = ProductRepository(module_db)

    create_cat_h = CreateCategoryCommandHandler(cat_repo, clock, module_db)
    create_prod_h = CreateProductCommandHandler(cat_repo, prod_repo, clock, module_db)
    publish_h = PublishProductCommandHandler(prod_repo, clock, module_db)
    update_details_h = UpdateProductDetailsCommandHandler(prod_repo, clock, module_db)
    update_price_h = UpdateProductPriceCommandHandler(prod_repo, clock, module_db)
    discontinue_h = DiscontinueProductCommandHandler(prod_repo, clock, module_db)

    get_cats_q = GetCategoriesQueryHandler(query_executor)
    get_prod_q = GetProductByIdQueryHandler(query_executor)
    search_q = SearchProductsQueryHandler(query_executor)
    public_api = CatalogPublicApiService(query_executor)

    pub_ev_h = ProductPublishedDomainEventHandler(event_bus)
    price_ev_h = ProductPriceUpdatedDomainEventHandler(event_bus)
    disc_ev_h = ProductDiscontinuedDomainEventHandler(event_bus)

    module_db.register_domain_event(
        ProductPublishedDomainEvent,
        "ModularMonolith.Modules.Catalog.Domain.Products.ProductPublishedDomainEvent",
        serialize=lambda ev: {
            "id": str(ev.id),
            "occurredOnUtc": ev.occurred_on_utc.isoformat(),
            "productId": str(ev.product_id),
            "sku": ev.sku,
            "name": ev.name,
            "unitPrice": str(ev.unit_price),
            "currency": ev.currency,
            "initialStockQuantity": ev.initial_stock_quantity,
            "reorderThreshold": ev.reorder_threshold,
        },
        deserialize=lambda d: ProductPublishedDomainEvent(
            id=UUID(d["id"]),
            occurred_on_utc=datetime.fromisoformat(d["occurredOnUtc"]),
            product_id=UUID(d["productId"]),
            sku=str(d["sku"]),
            name=str(d["name"]),
            unit_price=Decimal(str(d["unitPrice"])),
            currency=str(d["currency"]),
            initial_stock_quantity=int(d["initialStockQuantity"]),
            reorder_threshold=int(d["reorderThreshold"]),
        ),
        handlers=[("ProductPublishedDomainEventHandler", pub_ev_h.handle)],
    )
    module_db.register_domain_event(
        ProductPriceUpdatedDomainEvent,
        "ModularMonolith.Modules.Catalog.Domain.Products.ProductPriceUpdatedDomainEvent",
        serialize=lambda ev: {
            "id": str(ev.id),
            "occurredOnUtc": ev.occurred_on_utc.isoformat(),
            "productId": str(ev.product_id),
            "sku": ev.sku,
            "previousUnitPrice": str(ev.previous_unit_price),
            "newUnitPrice": str(ev.new_unit_price),
            "currency": ev.currency,
        },
        deserialize=lambda d: ProductPriceUpdatedDomainEvent(
            id=UUID(d["id"]),
            occurred_on_utc=datetime.fromisoformat(d["occurredOnUtc"]),
            product_id=UUID(d["productId"]),
            sku=str(d["sku"]),
            previous_unit_price=Decimal(str(d["previousUnitPrice"])),
            new_unit_price=Decimal(str(d["newUnitPrice"])),
            currency=str(d["currency"]),
        ),
        handlers=[("ProductPriceUpdatedDomainEventHandler", price_ev_h.handle)],
    )
    module_db.register_domain_event(
        ProductDiscontinuedDomainEvent,
        "ModularMonolith.Modules.Catalog.Domain.Products.ProductDiscontinuedDomainEvent",
        serialize=lambda ev: {
            "id": str(ev.id),
            "occurredOnUtc": ev.occurred_on_utc.isoformat(),
            "productId": str(ev.product_id),
            "sku": ev.sku,
        },
        deserialize=lambda d: ProductDiscontinuedDomainEvent(
            id=UUID(d["id"]),
            occurred_on_utc=datetime.fromisoformat(d["occurredOnUtc"]),
            product_id=UUID(d["productId"]),
            sku=str(d["sku"]),
        ),
        handlers=[("ProductDiscontinuedDomainEventHandler", disc_ev_h.handle)],
    )

    catalog_app = CatalogApplication(
        create_category=module_db.wrap_command(create_cat_h.handle),
        get_categories=get_cats_q.handle,
        create_product=module_db.wrap_command(create_prod_h.handle),
        publish_product=module_db.wrap_command(publish_h.handle),
        update_product_details=module_db.wrap_command(update_details_h.handle),
        update_product_price=module_db.wrap_command(update_price_h.handle),
        discontinue_product=module_db.wrap_command(discontinue_h.handle),
        get_product_by_id=get_prod_q.handle,
        search_products=search_q.handle,
    )
    return catalog_app, module_db, public_api


__all__ = [
    "CatalogApplication",
    "CreateCategoryCommand",
    "CreateProductCommand",
    "apply_catalog_migrations",
    "build_catalog_module",
    "create_catalog_router",
]
