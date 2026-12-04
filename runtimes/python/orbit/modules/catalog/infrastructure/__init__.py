from __future__ import annotations

from datetime import datetime
from decimal import Decimal
from typing import Any
from uuid import UUID

from orbit.common.application import Clock, DbQueryExecutor, EventBus
from orbit.common.infrastructure import ModuleDatabase
from orbit.modules.catalog.application import (
    CatalogApplication,
    CreateCategoryCommandHandler,
    CreateProductCommandHandler,
    DiscontinueProductCommandHandler,
    GetCategoriesQueryHandler,
    GetProductByIdQueryHandler,
    ProductDiscontinuedDomainEventHandler,
    ProductPriceUpdatedDomainEventHandler,
    ProductPublishedDomainEventHandler,
    PublishProductCommandHandler,
    SearchProductsQueryHandler,
    UpdateProductDetailsCommandHandler,
    UpdateProductPriceCommandHandler,
)
from orbit.modules.catalog.domain import (
    ProductDiscontinuedDomainEvent,
    ProductPriceUpdatedDomainEvent,
    ProductPublishedDomainEvent,
)
from orbit.modules.catalog.infrastructure.categories import PostgresCategoryRepository
from orbit.modules.catalog.infrastructure.database import (
    CATALOG_MIGRATION_DDL,
    CATALOG_SCHEMA,
    apply_catalog_migrations,
)
from orbit.modules.catalog.infrastructure.inbox import CATALOG_INBOX_SQL
from orbit.modules.catalog.infrastructure.outbox import CATALOG_OUTBOX_SQL
from orbit.modules.catalog.infrastructure.products import PostgresProductRepository
from orbit.modules.catalog.infrastructure.public_api import CatalogPublicApiService
from orbit.modules.catalog.public_api import CatalogPublicApi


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
    cat_repo = PostgresCategoryRepository(module_db)
    prod_repo = PostgresProductRepository(module_db)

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
        "Orbit.Modules.Catalog.Domain.Products.ProductPublishedDomainEvent",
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
        "Orbit.Modules.Catalog.Domain.Products.ProductPriceUpdatedDomainEvent",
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
        "Orbit.Modules.Catalog.Domain.Products.ProductDiscontinuedDomainEvent",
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
    "CATALOG_MIGRATION_DDL",
    "CATALOG_SCHEMA",
    "PostgresCategoryRepository",
    "PostgresProductRepository",
    "apply_catalog_migrations",
    "build_catalog_module",
]
