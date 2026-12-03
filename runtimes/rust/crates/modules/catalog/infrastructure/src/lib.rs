use std::collections::HashMap;
use std::sync::atomic::Ordering;
use std::sync::Arc;

use async_trait::async_trait;
use chrono::{DateTime, Utc};
use orbit_catalog_application::{
    CatalogModuleApi, CatalogReadRepository, CatalogRepository, CategoryResponse, ProductResponse,
};
use orbit_catalog_domain::{
    CatalogErrors, Category, Product, ProductDiscontinuedDomainEvent,
    ProductPriceUpdatedDomainEvent, ProductPublishedDomainEvent, ProductStatus,
};
use orbit_catalog_public_api::{CatalogPublicApi, ProductSnapshot};
use orbit_common_application::{DateTimeProvider, EventBus, PagedList, SpanSink};
use orbit_common_domain::{AppError, DomainEventEnvelope, OrbitResult};
use orbit_common_infrastructure::{
    define_module_messaging_sql, insert_outbox_events_in_tx, spawn_module_outbox_processor,
    try_active_module_tx, ModuleMessagingSql, ModuleOutboxDispatcher, OutboxActivityTracker,
    OutboxWakeupSignal, RegisteredModuleSchema,
};
use sqlx::{PgPool, Row};
use tokio::task::JoinHandle;
use uuid::Uuid;

const MESSAGING_SQL: ModuleMessagingSql =
    define_module_messaging_sql!("catalog", "CatalogDbContext");

const MIGRATION_STATEMENTS: &[&str] = &[
    "CREATE SCHEMA IF NOT EXISTS catalog",
    r#"CREATE TABLE IF NOT EXISTS catalog.schema_migrations (
        version varchar(150) PRIMARY KEY,
        applied_at_utc timestamptz NOT NULL DEFAULT now()
    )"#,
    r#"CREATE TABLE IF NOT EXISTS catalog.outbox_messages (
        id uuid PRIMARY KEY,
        type varchar(300) NOT NULL,
        content jsonb NOT NULL,
        trace_parent varchar(128) NULL,
        occurred_on_utc timestamptz NOT NULL,
        processed_on_utc timestamptz NULL,
        error varchar(2000) NULL
    )"#,
    r#"CREATE INDEX IF NOT EXISTS ix_outbox_messages_processed_on_utc_occurred_on_utc
        ON catalog.outbox_messages (processed_on_utc, occurred_on_utc)"#,
    r#"CREATE TABLE IF NOT EXISTS catalog.outbox_message_consumers (
        outbox_message_id uuid NOT NULL,
        name varchar(500) NOT NULL,
        PRIMARY KEY (outbox_message_id, name)
    )"#,
    r#"CREATE TABLE IF NOT EXISTS catalog.inbox_messages (
        id uuid PRIMARY KEY,
        type varchar(300) NOT NULL,
        content jsonb NOT NULL,
        occurred_on_utc timestamptz NOT NULL,
        processed_on_utc timestamptz NOT NULL
    )"#,
    r#"CREATE TABLE IF NOT EXISTS catalog.inbox_message_consumers (
        inbox_message_id uuid NOT NULL,
        name varchar(500) NOT NULL,
        PRIMARY KEY (inbox_message_id, name)
    )"#,
    r#"CREATE TABLE IF NOT EXISTS catalog.categories (
        id uuid PRIMARY KEY,
        slug varchar(80) NOT NULL,
        name varchar(120) NOT NULL,
        description varchar(500) NOT NULL,
        created_at_utc timestamptz NOT NULL
    )"#,
    "CREATE UNIQUE INDEX IF NOT EXISTS ix_categories_slug ON catalog.categories (slug)",
    r#"CREATE TABLE IF NOT EXISTS catalog.products (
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
    )"#,
    "CREATE UNIQUE INDEX IF NOT EXISTS ix_products_sku ON catalog.products (sku)",
    "CREATE INDEX IF NOT EXISTS ix_products_category_id ON catalog.products (category_id)",
    "CREATE INDEX IF NOT EXISTS ix_products_status_category_id ON catalog.products (status, category_id)",
];

pub async fn migrate_catalog_schema(pool: &PgPool) -> Result<(), String> {
    for stmt in MIGRATION_STATEMENTS {
        sqlx::query(stmt)
            .execute(pool)
            .await
            .map_err(|e| format!("Catalog DDL failed: {e}"))?;
    }
    sqlx::query(
        "INSERT INTO catalog.schema_migrations (version) VALUES ('20261202105245_InitialCreate') ON CONFLICT (version) DO NOTHING",
    )
    .execute(pool)
    .await
    .map_err(|e| format!("Catalog schema_migrations insert failed: {e}"))?;
    Ok(())
}

struct PgCatalogRepository {
    pool: PgPool,
    wakeup: OutboxWakeupSignal,
}

#[async_trait]
impl CatalogRepository for PgCatalogRepository {
    async fn get_category_by_id(&self, id: Uuid) -> OrbitResult<Option<Category>> {
        let row_opt = sqlx::query(
            "SELECT id, slug, name, description, created_at_utc FROM catalog.categories WHERE id = $1",
        )
        .bind(id)
        .fetch_optional(&self.pool)
        .await
        .map_err(|e| AppError::failure("Catalog.DbError", e.to_string()))?;

        Ok(row_opt.map(|r| Category {
            id: r.get("id"),
            slug: r.get("slug"),
            name: r.get("name"),
            description: r.get("description"),
            created_at_utc: r.get("created_at_utc"),
        }))
    }

    async fn exists_category_by_slug(&self, slug: &str) -> OrbitResult<bool> {
        sqlx::query_scalar("SELECT EXISTS (SELECT 1 FROM catalog.categories WHERE slug = $1)")
            .bind(slug)
            .fetch_one(&self.pool)
            .await
            .map_err(|e| AppError::failure("Catalog.DbError", e.to_string()))
    }

    async fn insert_category(&self, category: &Category) -> OrbitResult<()> {
        let res = sqlx::query(
            "INSERT INTO catalog.categories (id, slug, name, description, created_at_utc) VALUES ($1, $2, $3, $4, $5)",
        )
        .bind(category.id)
        .bind(&category.slug)
        .bind(&category.name)
        .bind(&category.description)
        .bind(category.created_at_utc)
        .execute(&self.pool)
        .await;

        if let Err(err) = res {
            if let Some(db_err) = err.as_database_error() {
                if db_err.code().as_deref() == Some("23505") {
                    return Err(CatalogErrors::category_slug_exists());
                }
            }
            return Err(AppError::failure("Catalog.CategoryInsertFailed", err.to_string()));
        }
        Ok(())
    }

    async fn get_product_by_id(&self, id: Uuid) -> OrbitResult<Option<Product>> {
        let row_opt = sqlx::query(
            r#"SELECT id, category_id, sku, name, description, unit_price, currency, weight_grams,
                      initial_stock_quantity, reorder_threshold, status, created_at_utc, updated_at_utc
               FROM catalog.products
               WHERE id = $1"#,
        )
        .bind(id)
        .fetch_optional(&self.pool)
        .await
        .map_err(|e| AppError::failure("Catalog.DbError", e.to_string()))?;

        Ok(row_opt.map(|r| {
            let status_raw: String = r.get("status");
            Product::rehydrate(
                r.get("id"),
                r.get("category_id"),
                r.get("sku"),
                r.get("name"),
                r.get("description"),
                r.get("unit_price"),
                r.get("currency"),
                r.get("weight_grams"),
                r.get("initial_stock_quantity"),
                r.get("reorder_threshold"),
                ProductStatus::parse(&status_raw),
                r.get("created_at_utc"),
                r.get("updated_at_utc"),
            )
        }))
    }

    async fn exists_product_by_sku(&self, sku: &str) -> OrbitResult<bool> {
        sqlx::query_scalar("SELECT EXISTS (SELECT 1 FROM catalog.products WHERE sku = $1)")
            .bind(sku)
            .fetch_one(&self.pool)
            .await
            .map_err(|e| AppError::failure("Catalog.DbError", e.to_string()))
    }

    async fn insert_product(
        &self,
        product: &Product,
        events: &[DomainEventEnvelope],
    ) -> OrbitResult<()> {
        if let Some(shared) = try_active_module_tx("catalog") {
            let mut guard = shared.tx.lock().await;
            let tx = guard
                .as_mut()
                .ok_or_else(|| AppError::failure("Catalog.TxClosed", "Active tx missing"))?;
            write_product_insert(tx, product).await?;
            if insert_outbox_events_in_tx(tx, &MESSAGING_SQL, events).await? {
                shared.wrote_outbox.store(true, Ordering::SeqCst);
            }
            return Ok(());
        }

        let mut tx = self
            .pool
            .begin()
            .await
            .map_err(|e| AppError::failure("Catalog.BeginTx", e.to_string()))?;
        write_product_insert(&mut tx, product).await?;
        let wrote = insert_outbox_events_in_tx(&mut tx, &MESSAGING_SQL, events).await?;
        tx.commit()
            .await
            .map_err(|e| AppError::failure("Catalog.CommitTx", e.to_string()))?;
        if wrote {
            self.wakeup.pulse();
        }
        Ok(())
    }

    async fn update_product(
        &self,
        product: &Product,
        events: &[DomainEventEnvelope],
    ) -> OrbitResult<()> {
        if let Some(shared) = try_active_module_tx("catalog") {
            let mut guard = shared.tx.lock().await;
            let tx = guard
                .as_mut()
                .ok_or_else(|| AppError::failure("Catalog.TxClosed", "Active tx missing"))?;
            write_product_update(tx, product).await?;
            if insert_outbox_events_in_tx(tx, &MESSAGING_SQL, events).await? {
                shared.wrote_outbox.store(true, Ordering::SeqCst);
            }
            return Ok(());
        }

        let mut tx = self
            .pool
            .begin()
            .await
            .map_err(|e| AppError::failure("Catalog.BeginTx", e.to_string()))?;
        write_product_update(&mut tx, product).await?;
        let wrote = insert_outbox_events_in_tx(&mut tx, &MESSAGING_SQL, events).await?;
        tx.commit()
            .await
            .map_err(|e| AppError::failure("Catalog.CommitTx", e.to_string()))?;
        if wrote {
            self.wakeup.pulse();
        }
        Ok(())
    }
}

async fn write_product_insert(
    tx: &mut sqlx::Transaction<'_, sqlx::Postgres>,
    product: &Product,
) -> OrbitResult<()> {
    let res = sqlx::query(
        r#"INSERT INTO catalog.products (
            id, category_id, sku, name, description, unit_price, currency,
            weight_grams, initial_stock_quantity, reorder_threshold, status,
            created_at_utc, updated_at_utc
        ) VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $11, $12, $13)"#,
    )
    .bind(product.id)
    .bind(product.category_id)
    .bind(&product.sku)
    .bind(&product.name)
    .bind(&product.description)
    .bind(product.unit_price)
    .bind(&product.currency)
    .bind(product.weight_grams)
    .bind(product.initial_stock_quantity)
    .bind(product.reorder_threshold)
    .bind(product.status.as_str())
    .bind(product.created_at_utc)
    .bind(product.updated_at_utc)
    .execute(&mut **tx)
    .await;

    if let Err(err) = res {
        if let Some(db_err) = err.as_database_error() {
            if db_err.code().as_deref() == Some("23505") {
                return Err(CatalogErrors::duplicate_sku(&product.sku));
            }
        }
        return Err(AppError::failure(
            "Catalog.ProductInsertFailed",
            err.to_string(),
        ));
    }
    Ok(())
}

async fn write_product_update(
    tx: &mut sqlx::Transaction<'_, sqlx::Postgres>,
    product: &Product,
) -> OrbitResult<()> {
    sqlx::query(
        r#"UPDATE catalog.products
           SET name = $2, description = $3, unit_price = $4, weight_grams = $5,
               status = $6, updated_at_utc = $7
           WHERE id = $1"#,
    )
    .bind(product.id)
    .bind(&product.name)
    .bind(&product.description)
    .bind(product.unit_price)
    .bind(product.weight_grams)
    .bind(product.status.as_str())
    .bind(product.updated_at_utc)
    .execute(&mut **tx)
    .await
    .map_err(|e| AppError::failure("Catalog.ProductUpdateFailed", e.to_string()))?;
    Ok(())
}

struct PgCatalogReadRepository {
    pool: PgPool,
}

#[async_trait]
impl CatalogReadRepository for PgCatalogReadRepository {
    async fn get_categories(&self) -> OrbitResult<Vec<CategoryResponse>> {
        let rows = sqlx::query(
            r#"SELECT
                c.id,
                c.slug,
                c.name,
                c.description,
                COUNT(p.id)::int AS product_count,
                c.created_at_utc
            FROM catalog.categories c
            LEFT JOIN catalog.products p ON p.category_id = c.id
            GROUP BY c.id, c.slug, c.name, c.description, c.created_at_utc
            ORDER BY c.name ASC"#,
        )
        .fetch_all(&self.pool)
        .await
        .map_err(|e| AppError::failure("Catalog.QueryError", e.to_string()))?;

        Ok(rows
            .into_iter()
            .map(|r| CategoryResponse {
                id: r.get("id"),
                slug: r.get("slug"),
                name: r.get("name"),
                description: r.get("description"),
                product_count: r.get("product_count"),
                created_at_utc: r.get("created_at_utc"),
            })
            .collect())
    }

    async fn get_product_by_id(&self, product_id: Uuid) -> OrbitResult<Option<ProductResponse>> {
        let row_opt = sqlx::query(
            r#"SELECT
                p.id,
                p.category_id,
                c.name AS category_name,
                p.sku,
                p.name,
                p.description,
                p.unit_price,
                p.currency,
                p.weight_grams,
                p.initial_stock_quantity,
                p.reorder_threshold,
                p.status,
                p.created_at_utc,
                p.updated_at_utc
            FROM catalog.products p
            JOIN catalog.categories c ON c.id = p.category_id
            WHERE p.id = $1"#,
        )
        .bind(product_id)
        .fetch_optional(&self.pool)
        .await
        .map_err(|e| AppError::failure("Catalog.QueryError", e.to_string()))?;

        Ok(row_opt.map(|r| map_product_row(&r)))
    }

    async fn search_products(
        &self,
        search_term: Option<&str>,
        category_id: Option<Uuid>,
        status: Option<&str>,
        page: i32,
        page_size: i32,
    ) -> OrbitResult<PagedList<ProductResponse>> {
        let pattern = search_term.map(|s| format!("%{s}%"));
        let offset = (page - 1) * page_size;

        let total_count: i32 = sqlx::query_scalar(
            r#"SELECT COUNT(*)::int
               FROM catalog.products p
               WHERE ($1::uuid IS NULL OR p.category_id = $1)
                 AND ($2::text IS NULL OR p.status = $2)
                 AND ($3::text IS NULL OR p.name ILIKE $3 OR p.sku ILIKE $3)"#,
        )
        .bind(category_id)
        .bind(status)
        .bind(pattern.as_deref())
        .fetch_one(&self.pool)
        .await
        .map_err(|e| AppError::failure("Catalog.QueryError", e.to_string()))?;

        let rows = sqlx::query(
            r#"SELECT
                p.id,
                p.category_id,
                c.name AS category_name,
                p.sku,
                p.name,
                p.description,
                p.unit_price,
                p.currency,
                p.weight_grams,
                p.initial_stock_quantity,
                p.reorder_threshold,
                p.status,
                p.created_at_utc,
                p.updated_at_utc
            FROM catalog.products p
            JOIN catalog.categories c ON c.id = p.category_id
            WHERE ($1::uuid IS NULL OR p.category_id = $1)
              AND ($2::text IS NULL OR p.status = $2)
              AND ($3::text IS NULL OR p.name ILIKE $3 OR p.sku ILIKE $3)
            ORDER BY p.created_at_utc DESC
            LIMIT $4 OFFSET $5"#,
        )
        .bind(category_id)
        .bind(status)
        .bind(pattern.as_deref())
        .bind(page_size as i64)
        .bind(offset as i64)
        .fetch_all(&self.pool)
        .await
        .map_err(|e| AppError::failure("Catalog.QueryError", e.to_string()))?;

        let items = rows.iter().map(map_product_row).collect();
        Ok(PagedList::new(items, page, page_size, total_count))
    }
}

fn map_product_row(r: &sqlx::postgres::PgRow) -> ProductResponse {
    ProductResponse {
        id: r.get("id"),
        category_id: r.get("category_id"),
        category_name: r.get("category_name"),
        sku: r.get("sku"),
        name: r.get("name"),
        description: r.get("description"),
        unit_price: r.get("unit_price"),
        currency: r.get("currency"),
        weight_grams: r.get("weight_grams"),
        initial_stock_quantity: r.get("initial_stock_quantity"),
        reorder_threshold: r.get("reorder_threshold"),
        status: r.get("status"),
        created_at_utc: r.get("created_at_utc"),
        updated_at_utc: r.get("updated_at_utc"),
    }
}

struct PgCatalogPublicApi {
    pool: PgPool,
}

#[async_trait]
impl CatalogPublicApi for PgCatalogPublicApi {
    async fn get_active_products_by_ids(
        &self,
        product_ids: &[Uuid],
    ) -> OrbitResult<HashMap<Uuid, ProductSnapshot>> {
        if product_ids.is_empty() {
            return Ok(HashMap::new());
        }

        let rows = sqlx::query(
            r#"SELECT id, sku, name, unit_price, currency, weight_grams
               FROM catalog.products
               WHERE id = ANY($1) AND status = 'Active'"#,
        )
        .bind(product_ids)
        .fetch_all(&self.pool)
        .await
        .map_err(|e| AppError::failure("Catalog.PublicApiError", e.to_string()))?;

        let mut map = HashMap::with_capacity(rows.len());
        for r in rows {
            let id: Uuid = r.get("id");
            map.insert(
                id,
                ProductSnapshot {
                    product_id: id,
                    sku: r.get("sku"),
                    name: r.get("name"),
                    unit_price: r.get("unit_price"),
                    currency: r.get("currency"),
                    weight_grams: r.get("weight_grams"),
                },
            );
        }
        Ok(map)
    }
}

struct CatalogOutboxDispatcher {
    api: Arc<CatalogModuleApi>,
}

#[async_trait]
impl ModuleOutboxDispatcher for CatalogOutboxDispatcher {
    fn handlers_for(&self, event_type: &str) -> Vec<&'static str> {
        match event_type {
            ProductPublishedDomainEvent::EVENT_TYPE => vec!["ProductPublishedDomainEventHandler"],
            ProductPriceUpdatedDomainEvent::EVENT_TYPE => {
                vec!["ProductPriceUpdatedDomainEventHandler"]
            }
            ProductDiscontinuedDomainEvent::EVENT_TYPE => {
                vec!["ProductDiscontinuedDomainEventHandler"]
            }
            _ => Vec::new(),
        }
    }

    async fn dispatch(
        &self,
        handler_name: &str,
        event_id: Uuid,
        _event_type: &str,
        occurred_on_utc: DateTime<Utc>,
        content: &serde_json::Value,
    ) -> OrbitResult<()> {
        match handler_name {
            "ProductPublishedDomainEventHandler" => {
                let ev: ProductPublishedDomainEvent = serde_json::from_value(content.clone())
                    .map_err(|e| AppError::failure("Outbox.Deserialize", e.to_string()))?;
                self.api
                    .on_product_published_domain_event(event_id, occurred_on_utc, ev)
                    .await
            }
            "ProductPriceUpdatedDomainEventHandler" => {
                let ev: ProductPriceUpdatedDomainEvent = serde_json::from_value(content.clone())
                    .map_err(|e| AppError::failure("Outbox.Deserialize", e.to_string()))?;
                self.api
                    .on_product_price_updated_domain_event(event_id, occurred_on_utc, ev)
                    .await
            }
            "ProductDiscontinuedDomainEventHandler" => {
                let ev: ProductDiscontinuedDomainEvent = serde_json::from_value(content.clone())
                    .map_err(|e| AppError::failure("Outbox.Deserialize", e.to_string()))?;
                self.api
                    .on_product_discontinued_domain_event(event_id, occurred_on_utc, ev)
                    .await
            }
            _ => Ok(()),
        }
    }
}

pub struct CatalogModuleRuntime {
    pub api: Arc<CatalogModuleApi>,
    pub public_api: Arc<dyn CatalogPublicApi>,
    pub schema_descriptor: RegisteredModuleSchema,
    pub outbox_handle: JoinHandle<()>,
}

pub fn build_catalog_module(
    pool: PgPool,
    clock: Arc<dyn DateTimeProvider>,
    event_bus: Arc<dyn EventBus>,
    outbox_tracker: Arc<OutboxActivityTracker>,
    span_sink: Option<Arc<dyn SpanSink>>,
) -> CatalogModuleRuntime {
    let wakeup = OutboxWakeupSignal::new();
    let repo = Arc::new(PgCatalogRepository {
        pool: pool.clone(),
        wakeup: wakeup.clone(),
    });
    let read_repo = Arc::new(PgCatalogReadRepository { pool: pool.clone() });
    let public_api: Arc<dyn CatalogPublicApi> = Arc::new(PgCatalogPublicApi { pool: pool.clone() });

    let api = Arc::new(CatalogModuleApi::new(repo, read_repo, clock, event_bus));
    let dispatcher = Arc::new(CatalogOutboxDispatcher {
        api: Arc::clone(&api),
    });
    let outbox_handle = spawn_module_outbox_processor(
        pool,
        MESSAGING_SQL,
        wakeup,
        outbox_tracker,
        dispatcher,
        span_sink,
    );

    CatalogModuleRuntime {
        api,
        public_api,
        schema_descriptor: RegisteredModuleSchema {
            module_name: "Catalog".into(),
            schema_name: "catalog".into(),
            db_context: "CatalogDbContext".into(),
        },
        outbox_handle,
    }
}
