from __future__ import annotations

from datetime import datetime
from decimal import Decimal
from typing import Any
from uuid import UUID

from orbit.common.application import Clock, DbQueryExecutor, EventBus
from orbit.common.infrastructure import InboxSql, ModuleDatabase, OutboxSql
from orbit.modules.catalog.application import (
    CatalogApplication,
    CatalogPublicApiService,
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
    Category,
    Product,
    ProductDiscontinuedDomainEvent,
    ProductPriceUpdatedDomainEvent,
    ProductPublishedDomainEvent,
    ProductStatus,
)
from orbit.modules.catalog.public_api import CatalogPublicApi

CATALOG_MIGRATION_DDL = """
CREATE SCHEMA IF NOT EXISTS catalog;

CREATE TABLE IF NOT EXISTS catalog.schema_migrations (
    version varchar(150) PRIMARY KEY,
    applied_at_utc timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS catalog.outbox_messages (
    id uuid PRIMARY KEY,
    type varchar(300) NOT NULL,
    content jsonb NOT NULL,
    trace_parent varchar(128) NULL,
    occurred_on_utc timestamptz NOT NULL,
    processed_on_utc timestamptz NULL,
    error varchar(2000) NULL
);
CREATE INDEX IF NOT EXISTS ix_outbox_messages_processed_on_utc_occurred_on_utc
    ON catalog.outbox_messages (processed_on_utc, occurred_on_utc);

CREATE TABLE IF NOT EXISTS catalog.outbox_message_consumers (
    outbox_message_id uuid NOT NULL,
    name varchar(500) NOT NULL,
    PRIMARY KEY (outbox_message_id, name)
);

CREATE TABLE IF NOT EXISTS catalog.inbox_messages (
    id uuid PRIMARY KEY,
    type varchar(300) NOT NULL,
    content jsonb NOT NULL,
    occurred_on_utc timestamptz NOT NULL,
    processed_on_utc timestamptz NOT NULL
);

CREATE TABLE IF NOT EXISTS catalog.inbox_message_consumers (
    inbox_message_id uuid NOT NULL,
    name varchar(500) NOT NULL,
    PRIMARY KEY (inbox_message_id, name)
);

CREATE TABLE IF NOT EXISTS catalog.categories (
    id uuid PRIMARY KEY,
    slug varchar(80) NOT NULL,
    name varchar(120) NOT NULL,
    description varchar(500) NOT NULL,
    created_at_utc timestamptz NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS ix_categories_slug ON catalog.categories (slug);

CREATE TABLE IF NOT EXISTS catalog.products (
    id uuid PRIMARY KEY,
    category_id uuid NOT NULL REFERENCES catalog.categories(id) ON DELETE RESTRICT,
    sku varchar(40) NOT NULL,
    name varchar(200) NOT NULL,
    description varchar(2000) NOT NULL,
    unit_price numeric(18,2) NOT NULL,
    currency varchar(3) NOT NULL,
    weight_grams integer NOT NULL,
    initial_stock_quantity integer NOT NULL,
    reorder_threshold integer NOT NULL,
    status varchar(30) NOT NULL,
    created_at_utc timestamptz NOT NULL,
    updated_at_utc timestamptz NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS ix_products_sku ON catalog.products (sku);
CREATE INDEX IF NOT EXISTS ix_products_category_id ON catalog.products (category_id);
CREATE INDEX IF NOT EXISTS ix_products_status_category_id ON catalog.products (status, category_id);
"""

_RECORD_MIGRATION_SQL = (
    "INSERT INTO catalog.schema_migrations (version) VALUES (%s) ON CONFLICT (version) DO NOTHING"
)

_CATALOG_OUTBOX_SQL = OutboxSql(
    insert_message=(
        "INSERT INTO catalog.outbox_messages "
        "(id, type, content, trace_parent, occurred_on_utc, processed_on_utc, error) "
        "VALUES (%s, %s, %s::jsonb, %s, %s, NULL, NULL)"
    ),
    fetch_unprocessed=(
        "SELECT id, type, content, trace_parent, occurred_on_utc "
        "FROM catalog.outbox_messages "
        "WHERE processed_on_utc IS NULL "
        "ORDER BY occurred_on_utc ASC LIMIT %s"
    ),
    check_consumer="SELECT 1 FROM catalog.outbox_message_consumers WHERE outbox_message_id = %s AND name = %s",
    insert_consumer=(
        "INSERT INTO catalog.outbox_message_consumers (outbox_message_id, name) "
        "VALUES (%s, %s) ON CONFLICT (outbox_message_id, name) DO NOTHING"
    ),
    mark_processed="UPDATE catalog.outbox_messages SET processed_on_utc = %s, error = %s WHERE id = %s",
)

_CATALOG_INBOX_SQL = InboxSql(
    check_consumer="SELECT 1 FROM catalog.inbox_message_consumers WHERE inbox_message_id = %s AND name = %s",
    insert_message=(
        "INSERT INTO catalog.inbox_messages (id, type, content, occurred_on_utc, processed_on_utc) "
        "VALUES (%s, %s, %s::jsonb, %s, %s) ON CONFLICT (id) DO NOTHING"
    ),
    insert_consumer="INSERT INTO catalog.inbox_message_consumers (inbox_message_id, name) VALUES (%s, %s)",
)


async def apply_catalog_migrations(pool: Any) -> None:
    async with pool.connection() as conn, conn.transaction(), conn.cursor() as cur:
        await cur.execute(CATALOG_MIGRATION_DDL)
        await cur.execute(_RECORD_MIGRATION_SQL, ("20261202105244_InitialCreate",))


class PostgresCategoryRepository:
    _SELECT_BY_ID = "SELECT id, slug, name, description, created_at_utc FROM catalog.categories WHERE id = %s"
    _EXISTS_BY_SLUG = "SELECT 1 FROM catalog.categories WHERE slug = %s LIMIT 1"
    _INSERT = """
        INSERT INTO catalog.categories (id, slug, name, description, created_at_utc)
        VALUES (%s, %s, %s, %s, %s)
    """

    def __init__(self, module_db: ModuleDatabase) -> None:
        self._db = module_db

    async def get_by_id(self, category_id: UUID) -> Category | None:
        scope = self._db.require_scope()
        async with scope.conn.cursor() as cur:
            await cur.execute(self._SELECT_BY_ID, (category_id,))
            row = await cur.fetchone()
        if row is None:
            return None
        cat = Category(
            category_id=row["id"],
            slug=row["slug"],
            name=row["name"],
            description=row["description"],
            created_at_utc=row["created_at_utc"],
        )
        scope.track(cat)
        return cat

    async def exists_by_slug(self, slug: str) -> bool:
        scope = self._db.require_scope()
        async with scope.conn.cursor() as cur:
            await cur.execute(self._EXISTS_BY_SLUG, (slug,))
            return await cur.fetchone() is not None

    def insert(self, category: Category) -> None:
        scope = self._db.require_scope()
        scope.track(category)

        async def _op(conn: Any) -> None:
            async with conn.cursor() as cur:
                await cur.execute(
                    self._INSERT,
                    (category.id, category.slug, category.name, category.description, category.created_at_utc),
                )

        scope.stage(_op)


class PostgresProductRepository:
    _SELECT_BY_ID = """
        SELECT id, category_id, sku, name, description, unit_price, currency, weight_grams,
               initial_stock_quantity, reorder_threshold, status, created_at_utc, updated_at_utc
        FROM catalog.products
        WHERE id = %s
    """
    _EXISTS_BY_SKU = "SELECT 1 FROM catalog.products WHERE sku = %s LIMIT 1"
    _INSERT = """
        INSERT INTO catalog.products (
            id, category_id, sku, name, description, unit_price, currency, weight_grams,
            initial_stock_quantity, reorder_threshold, status, created_at_utc, updated_at_utc
        )
        VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s)
    """
    _UPDATE = """
        UPDATE catalog.products
        SET name = %s,
            description = %s,
            unit_price = %s,
            weight_grams = %s,
            status = %s,
            updated_at_utc = %s
        WHERE id = %s
    """

    def __init__(self, module_db: ModuleDatabase) -> None:
        self._db = module_db

    async def get_by_id(self, product_id: UUID) -> Product | None:
        scope = self._db.require_scope()
        async with scope.conn.cursor() as cur:
            await cur.execute(self._SELECT_BY_ID, (product_id,))
            row = await cur.fetchone()
        if row is None:
            return None
        prod = Product(
            product_id=row["id"],
            category_id=row["category_id"],
            sku=row["sku"],
            name=row["name"],
            description=row["description"],
            unit_price=Decimal(str(row["unit_price"])),
            currency=row["currency"],
            weight_grams=int(row["weight_grams"]),
            initial_stock_quantity=int(row["initial_stock_quantity"]),
            reorder_threshold=int(row["reorder_threshold"]),
            status=ProductStatus(row["status"]),
            created_at_utc=row["created_at_utc"],
            updated_at_utc=row["updated_at_utc"],
        )
        scope.track(prod)
        return prod

    async def exists_by_sku(self, sku: str) -> bool:
        scope = self._db.require_scope()
        async with scope.conn.cursor() as cur:
            await cur.execute(self._EXISTS_BY_SKU, (sku,))
            return await cur.fetchone() is not None

    def insert(self, product: Product) -> None:
        scope = self._db.require_scope()
        scope.track(product)

        async def _op(conn: Any) -> None:
            async with conn.cursor() as cur:
                await cur.execute(
                    self._INSERT,
                    (
                        product.id,
                        product.category_id,
                        product.sku,
                        product.name,
                        product.description,
                        product.unit_price,
                        product.currency,
                        product.weight_grams,
                        product.initial_stock_quantity,
                        product.reorder_threshold,
                        str(product.status),
                        product.created_at_utc,
                        product.updated_at_utc,
                    ),
                )

        scope.stage(_op)

    def update(self, product: Product) -> None:
        scope = self._db.require_scope()
        scope.track(product)

        async def _op(conn: Any) -> None:
            async with conn.cursor() as cur:
                await cur.execute(
                    self._UPDATE,
                    (
                        product.name,
                        product.description,
                        product.unit_price,
                        product.weight_grams,
                        str(product.status),
                        product.updated_at_utc,
                        product.id,
                    ),
                )

        scope.stage(_op)


def build_catalog_module(
    pool: Any,
    query_executor: DbQueryExecutor,
    event_bus: EventBus,
    clock: Clock,
) -> tuple[CatalogApplication, ModuleDatabase, CatalogPublicApi]:
    module_db = ModuleDatabase(
        pool=pool,
        module_name="Catalog",
        schema_name="catalog",
        db_context_name="CatalogDbContext",
        outbox_sql=_CATALOG_OUTBOX_SQL,
        inbox_sql=_CATALOG_INBOX_SQL,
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
