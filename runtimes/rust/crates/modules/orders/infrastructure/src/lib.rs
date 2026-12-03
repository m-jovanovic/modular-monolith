use std::collections::HashMap;
use std::sync::atomic::Ordering;
use std::sync::Arc;

use async_trait::async_trait;
use chrono::{DateTime, Utc};
use orbit_catalog_public_api::CatalogPublicApi;
use orbit_common_application::{DateTimeProvider, EventBus, PagedList, SpanSink};
use orbit_common_domain::{AppError, DomainEventEnvelope, OrbitResult};
use orbit_common_event_bus::{SubscriptionRegistrar, TypedIntegrationEventHandler};
use orbit_common_infrastructure::{
    define_module_messaging_sql, insert_outbox_events_in_tx, spawn_module_outbox_processor,
    try_active_module_tx, IdempotentInboxHandler, ModuleMessagingSql, ModuleOutboxDispatcher,
    OutboxActivityTracker, OutboxWakeupSignal, RegisteredModuleSchema,
};
use orbit_inventory_integration_events::{
    OrderStockRejectedIntegrationEvent, OrderStockReservedIntegrationEvent,
};
use orbit_orders_application::{
    OrderItemResponse, OrderResponse, OrdersModuleApi, OrdersOverviewResponse,
    OrdersReadRepository, OrdersRepository,
};
use orbit_orders_domain::{
    Customer, Order, OrderCancelledDomainEvent, OrderItem, OrderPlacedDomainEvent, OrderStatus,
};
use orbit_shipments_integration_events::{
    ShipmentDeliveredIntegrationEvent, ShipmentDispatchedIntegrationEvent,
};
use orbit_users_integration_events::{
    UserProfileUpdatedIntegrationEvent, UserRegisteredIntegrationEvent,
};
use sqlx::{PgPool, Postgres, Row, Transaction};
use tokio::task::JoinHandle;
use uuid::Uuid;

const MESSAGING_SQL: ModuleMessagingSql =
    define_module_messaging_sql!("orders", "OrdersDbContext");

const MIGRATION_STATEMENTS: &[&str] = &[
    "CREATE SCHEMA IF NOT EXISTS orders",
    r#"CREATE TABLE IF NOT EXISTS orders.schema_migrations (
        version varchar(150) PRIMARY KEY,
        applied_at_utc timestamptz NOT NULL DEFAULT now()
    )"#,
    r#"CREATE TABLE IF NOT EXISTS orders.outbox_messages (
        id uuid PRIMARY KEY,
        type varchar(300) NOT NULL,
        content jsonb NOT NULL,
        trace_parent varchar(128) NULL,
        occurred_on_utc timestamptz NOT NULL,
        processed_on_utc timestamptz NULL,
        error varchar(2000) NULL
    )"#,
    r#"CREATE INDEX IF NOT EXISTS ix_outbox_messages_processed_on_utc_occurred_on_utc
        ON orders.outbox_messages (processed_on_utc, occurred_on_utc)"#,
    r#"CREATE TABLE IF NOT EXISTS orders.outbox_message_consumers (
        outbox_message_id uuid NOT NULL,
        name varchar(500) NOT NULL,
        PRIMARY KEY (outbox_message_id, name)
    )"#,
    r#"CREATE TABLE IF NOT EXISTS orders.inbox_messages (
        id uuid PRIMARY KEY,
        type varchar(300) NOT NULL,
        content jsonb NOT NULL,
        occurred_on_utc timestamptz NOT NULL,
        processed_on_utc timestamptz NOT NULL
    )"#,
    r#"CREATE TABLE IF NOT EXISTS orders.inbox_message_consumers (
        inbox_message_id uuid NOT NULL,
        name varchar(500) NOT NULL,
        PRIMARY KEY (inbox_message_id, name)
    )"#,
    r#"CREATE TABLE IF NOT EXISTS orders.customers (
        id uuid PRIMARY KEY,
        email varchar(256) NOT NULL,
        first_name varchar(100) NOT NULL,
        last_name varchar(100) NOT NULL,
        created_at_utc timestamptz NOT NULL
    )"#,
    "CREATE INDEX IF NOT EXISTS ix_customers_email ON orders.customers (email)",
    r#"CREATE TABLE IF NOT EXISTS orders.orders (
        id uuid PRIMARY KEY,
        order_number varchar(40) NOT NULL,
        customer_id uuid NOT NULL,
        customer_name varchar(200) NOT NULL,
        customer_email varchar(256) NOT NULL,
        shipping_street varchar(250) NOT NULL,
        shipping_city varchar(100) NOT NULL,
        shipping_country varchar(100) NOT NULL,
        shipping_postal_code varchar(30) NOT NULL,
        currency varchar(3) NOT NULL,
        total_amount numeric(18,2) NOT NULL,
        status varchar(30) NOT NULL,
        carrier varchar(80) NULL,
        tracking_code varchar(80) NULL,
        rejection_reason varchar(1000) NULL,
        cancellation_reason varchar(500) NULL,
        created_at_utc timestamptz NOT NULL,
        updated_at_utc timestamptz NOT NULL
    )"#,
    "CREATE UNIQUE INDEX IF NOT EXISTS ix_orders_order_number ON orders.orders (order_number)",
    "CREATE INDEX IF NOT EXISTS ix_orders_customer_id_created_at_utc ON orders.orders (customer_id, created_at_utc)",
    "CREATE INDEX IF NOT EXISTS ix_orders_status ON orders.orders (status)",
    r#"CREATE TABLE IF NOT EXISTS orders.order_items (
        id uuid PRIMARY KEY,
        order_id uuid NOT NULL REFERENCES orders.orders(id) ON DELETE CASCADE,
        product_id uuid NOT NULL,
        sku varchar(40) NOT NULL,
        product_name varchar(200) NOT NULL,
        quantity integer NOT NULL,
        unit_price numeric(18,2) NOT NULL,
        line_total numeric(18,2) NOT NULL
    )"#,
    "CREATE INDEX IF NOT EXISTS ix_order_items_order_id ON orders.order_items (order_id)",
];

pub async fn migrate_orders_schema(pool: &PgPool) -> Result<(), String> {
    for stmt in MIGRATION_STATEMENTS {
        sqlx::query(stmt)
            .execute(pool)
            .await
            .map_err(|e| format!("Orders DDL failed: {e}"))?;
    }
    sqlx::query(
        "INSERT INTO orders.schema_migrations (version) VALUES ('20261202105303_InitialCreate') ON CONFLICT (version) DO NOTHING",
    )
    .execute(pool)
    .await
    .map_err(|e| format!("Orders schema_migrations insert failed: {e}"))?;
    Ok(())
}

struct PgOrdersRepository {
    pool: PgPool,
    wakeup: OutboxWakeupSignal,
}

#[async_trait]
impl OrdersRepository for PgOrdersRepository {
    async fn get_customer_by_id(&self, id: Uuid) -> OrbitResult<Option<Customer>> {
        let sql =
            "SELECT id, email, first_name, last_name, created_at_utc FROM orders.customers WHERE id = $1";

        let row_opt = if let Some(shared) = try_active_module_tx("orders") {
            let mut guard = shared.tx.lock().await;
            let tx = guard
                .as_mut()
                .ok_or_else(|| AppError::failure("Orders.TxClosed", "Active tx missing"))?;
            sqlx::query(sql)
                .bind(id)
                .fetch_optional(&mut **tx)
                .await
                .map_err(|e| AppError::failure("Orders.DbError", e.to_string()))?
        } else {
            sqlx::query(sql)
                .bind(id)
                .fetch_optional(&self.pool)
                .await
                .map_err(|e| AppError::failure("Orders.DbError", e.to_string()))?
        };

        Ok(row_opt.map(|r| Customer {
            id: r.get("id"),
            email: r.get("email"),
            first_name: r.get("first_name"),
            last_name: r.get("last_name"),
            created_at_utc: r.get("created_at_utc"),
        }))
    }

    async fn insert_customer(&self, customer: &Customer) -> OrbitResult<()> {
        let sql = r#"INSERT INTO orders.customers (id, email, first_name, last_name, created_at_utc)
                     VALUES ($1, $2, $3, $4, $5)
                     ON CONFLICT (id) DO UPDATE SET first_name = EXCLUDED.first_name, last_name = EXCLUDED.last_name"#;

        if let Some(shared) = try_active_module_tx("orders") {
            let mut guard = shared.tx.lock().await;
            let tx = guard
                .as_mut()
                .ok_or_else(|| AppError::failure("Orders.TxClosed", "Active tx missing"))?;
            sqlx::query(sql)
                .bind(customer.id)
                .bind(&customer.email)
                .bind(&customer.first_name)
                .bind(&customer.last_name)
                .bind(customer.created_at_utc)
                .execute(&mut **tx)
                .await
                .map_err(|e| AppError::failure("Orders.CustomerInsertFailed", e.to_string()))?;
            return Ok(());
        }

        sqlx::query(sql)
            .bind(customer.id)
            .bind(&customer.email)
            .bind(&customer.first_name)
            .bind(&customer.last_name)
            .bind(customer.created_at_utc)
            .execute(&self.pool)
            .await
            .map_err(|e| AppError::failure("Orders.CustomerInsertFailed", e.to_string()))?;
        Ok(())
    }

    async fn update_customer(&self, customer: &Customer) -> OrbitResult<()> {
        let sql =
            "UPDATE orders.customers SET first_name = $2, last_name = $3 WHERE id = $1";
        if let Some(shared) = try_active_module_tx("orders") {
            let mut guard = shared.tx.lock().await;
            let tx = guard
                .as_mut()
                .ok_or_else(|| AppError::failure("Orders.TxClosed", "Active tx missing"))?;
            sqlx::query(sql)
                .bind(customer.id)
                .bind(&customer.first_name)
                .bind(&customer.last_name)
                .execute(&mut **tx)
                .await
                .map_err(|e| AppError::failure("Orders.CustomerUpdateFailed", e.to_string()))?;
            return Ok(());
        }

        sqlx::query(sql)
            .bind(customer.id)
            .bind(&customer.first_name)
            .bind(&customer.last_name)
            .execute(&self.pool)
            .await
            .map_err(|e| AppError::failure("Orders.CustomerUpdateFailed", e.to_string()))?;
        Ok(())
    }

    async fn get_order_by_id(&self, id: Uuid) -> OrbitResult<Option<Order>> {
        let head_sql = r#"SELECT id, order_number, customer_id, customer_name, customer_email,
                                 shipping_street, shipping_city, shipping_country, shipping_postal_code,
                                 currency, total_amount, status, carrier, tracking_code,
                                 rejection_reason, cancellation_reason, created_at_utc, updated_at_utc
                          FROM orders.orders
                          WHERE id = $1"#;
        let items_sql = r#"SELECT id, order_id, product_id, sku, product_name, quantity, unit_price, line_total
                           FROM orders.order_items
                           WHERE order_id = $1
                           ORDER BY sku ASC"#;

        if let Some(shared) = try_active_module_tx("orders") {
            let mut guard = shared.tx.lock().await;
            let tx = guard
                .as_mut()
                .ok_or_else(|| AppError::failure("Orders.TxClosed", "Active tx missing"))?;
            let Some(head) = sqlx::query(head_sql)
                .bind(id)
                .fetch_optional(&mut **tx)
                .await
                .map_err(|e| AppError::failure("Orders.DbError", e.to_string()))?
            else {
                return Ok(None);
            };
            let item_rows = sqlx::query(items_sql)
                .bind(id)
                .fetch_all(&mut **tx)
                .await
                .map_err(|e| AppError::failure("Orders.DbError", e.to_string()))?;
            return Ok(Some(map_order(&head, item_rows)));
        }

        let Some(head) = sqlx::query(head_sql)
            .bind(id)
            .fetch_optional(&self.pool)
            .await
            .map_err(|e| AppError::failure("Orders.DbError", e.to_string()))?
        else {
            return Ok(None);
        };
        let item_rows = sqlx::query(items_sql)
            .bind(id)
            .fetch_all(&self.pool)
            .await
            .map_err(|e| AppError::failure("Orders.DbError", e.to_string()))?;
        Ok(Some(map_order(&head, item_rows)))
    }

    async fn insert_order(
        &self,
        new_customer: Option<&Customer>,
        order: &Order,
        events: &[DomainEventEnvelope],
    ) -> OrbitResult<()> {
        if let Some(shared) = try_active_module_tx("orders") {
            let mut guard = shared.tx.lock().await;
            let tx = guard
                .as_mut()
                .ok_or_else(|| AppError::failure("Orders.TxClosed", "Active tx missing"))?;
            write_order_insert(tx, new_customer, order).await?;
            if insert_outbox_events_in_tx(tx, &MESSAGING_SQL, events).await? {
                shared.wrote_outbox.store(true, Ordering::SeqCst);
            }
            return Ok(());
        }

        let mut tx = self
            .pool
            .begin()
            .await
            .map_err(|e| AppError::failure("Orders.BeginTx", e.to_string()))?;
        write_order_insert(&mut tx, new_customer, order).await?;
        let wrote = insert_outbox_events_in_tx(&mut tx, &MESSAGING_SQL, events).await?;
        tx.commit()
            .await
            .map_err(|e| AppError::failure("Orders.CommitTx", e.to_string()))?;
        if wrote {
            self.wakeup.pulse();
        }
        Ok(())
    }

    async fn update_order(
        &self,
        order: &Order,
        events: &[DomainEventEnvelope],
    ) -> OrbitResult<()> {
        if let Some(shared) = try_active_module_tx("orders") {
            let mut guard = shared.tx.lock().await;
            let tx = guard
                .as_mut()
                .ok_or_else(|| AppError::failure("Orders.TxClosed", "Active tx missing"))?;
            write_order_update(tx, order).await?;
            if insert_outbox_events_in_tx(tx, &MESSAGING_SQL, events).await? {
                shared.wrote_outbox.store(true, Ordering::SeqCst);
            }
            return Ok(());
        }

        let mut tx = self
            .pool
            .begin()
            .await
            .map_err(|e| AppError::failure("Orders.BeginTx", e.to_string()))?;
        write_order_update(&mut tx, order).await?;
        let wrote = insert_outbox_events_in_tx(&mut tx, &MESSAGING_SQL, events).await?;
        tx.commit()
            .await
            .map_err(|e| AppError::failure("Orders.CommitTx", e.to_string()))?;
        if wrote {
            self.wakeup.pulse();
        }
        Ok(())
    }
}

fn map_order(head: &sqlx::postgres::PgRow, item_rows: Vec<sqlx::postgres::PgRow>) -> Order {
    let status_raw: String = head.get("status");
    let items = item_rows
        .into_iter()
        .map(|ir| OrderItem {
            id: ir.get("id"),
            order_id: ir.get("order_id"),
            product_id: ir.get("product_id"),
            sku: ir.get("sku"),
            product_name: ir.get("product_name"),
            quantity: ir.get("quantity"),
            unit_price: ir.get("unit_price"),
            line_total: ir.get("line_total"),
        })
        .collect();
    Order::rehydrate(
        head.get("id"),
        head.get("order_number"),
        head.get("customer_id"),
        head.get("customer_name"),
        head.get("customer_email"),
        head.get("shipping_street"),
        head.get("shipping_city"),
        head.get("shipping_country"),
        head.get("shipping_postal_code"),
        head.get("currency"),
        head.get("total_amount"),
        OrderStatus::parse(&status_raw),
        head.get("carrier"),
        head.get("tracking_code"),
        head.get("rejection_reason"),
        head.get("cancellation_reason"),
        head.get("created_at_utc"),
        head.get("updated_at_utc"),
        items,
    )
}

async fn write_order_insert(
    tx: &mut Transaction<'_, Postgres>,
    new_customer: Option<&Customer>,
    order: &Order,
) -> OrbitResult<()> {
    if let Some(c) = new_customer {
        sqlx::query(
            r#"INSERT INTO orders.customers (id, email, first_name, last_name, created_at_utc)
               VALUES ($1, $2, $3, $4, $5)
               ON CONFLICT (id) DO NOTHING"#,
        )
        .bind(c.id)
        .bind(&c.email)
        .bind(&c.first_name)
        .bind(&c.last_name)
        .bind(c.created_at_utc)
        .execute(&mut **tx)
        .await
        .map_err(|e| AppError::failure("Orders.CustomerInsertFailed", e.to_string()))?;
    }

    sqlx::query(
        r#"INSERT INTO orders.orders (
            id, order_number, customer_id, customer_name, customer_email,
            shipping_street, shipping_city, shipping_country, shipping_postal_code,
            currency, total_amount, status, carrier, tracking_code,
            rejection_reason, cancellation_reason, created_at_utc, updated_at_utc
        ) VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $11, $12, $13, $14, $15, $16, $17, $18)"#,
    )
    .bind(order.id)
    .bind(&order.order_number)
    .bind(order.customer_id)
    .bind(&order.customer_name)
    .bind(&order.customer_email)
    .bind(&order.shipping_street)
    .bind(&order.shipping_city)
    .bind(&order.shipping_country)
    .bind(&order.shipping_postal_code)
    .bind(&order.currency)
    .bind(order.total_amount)
    .bind(order.status.as_str())
    .bind(&order.carrier)
    .bind(&order.tracking_code)
    .bind(&order.rejection_reason)
    .bind(&order.cancellation_reason)
    .bind(order.created_at_utc)
    .bind(order.updated_at_utc)
    .execute(&mut **tx)
    .await
    .map_err(|e| AppError::failure("Orders.InsertFailed", e.to_string()))?;

    for item in &order.items {
        sqlx::query(
            r#"INSERT INTO orders.order_items (
                id, order_id, product_id, sku, product_name, quantity, unit_price, line_total
            ) VALUES ($1, $2, $3, $4, $5, $6, $7, $8)"#,
        )
        .bind(item.id)
        .bind(item.order_id)
        .bind(item.product_id)
        .bind(&item.sku)
        .bind(&item.product_name)
        .bind(item.quantity)
        .bind(item.unit_price)
        .bind(item.line_total)
        .execute(&mut **tx)
        .await
        .map_err(|e| AppError::failure("Orders.ItemInsertFailed", e.to_string()))?;
    }
    Ok(())
}

async fn write_order_update(tx: &mut Transaction<'_, Postgres>, order: &Order) -> OrbitResult<()> {
    sqlx::query(
        r#"UPDATE orders.orders
           SET status = $2,
               carrier = $3,
               tracking_code = $4,
               rejection_reason = $5,
               cancellation_reason = $6,
               updated_at_utc = $7
           WHERE id = $1"#,
    )
    .bind(order.id)
    .bind(order.status.as_str())
    .bind(&order.carrier)
    .bind(&order.tracking_code)
    .bind(&order.rejection_reason)
    .bind(&order.cancellation_reason)
    .bind(order.updated_at_utc)
    .execute(&mut **tx)
    .await
    .map_err(|e| AppError::failure("Orders.UpdateFailed", e.to_string()))?;
    Ok(())
}

struct PgOrdersReadRepository {
    pool: PgPool,
}

#[async_trait]
impl OrdersReadRepository for PgOrdersReadRepository {
    async fn get_order_by_id(&self, order_id: Uuid) -> OrbitResult<Option<OrderResponse>> {
        let Some(head) = sqlx::query(
            r#"SELECT
                o.id,
                o.order_number,
                o.customer_id,
                o.customer_name,
                o.customer_email,
                o.shipping_street,
                o.shipping_city,
                o.shipping_country,
                o.shipping_postal_code,
                o.currency,
                o.total_amount,
                o.status,
                o.carrier,
                o.tracking_code,
                o.rejection_reason,
                o.cancellation_reason,
                o.created_at_utc,
                o.updated_at_utc
            FROM orders.orders o
            WHERE o.id = $1"#,
        )
        .bind(order_id)
        .fetch_optional(&self.pool)
        .await
        .map_err(|e| AppError::failure("Orders.QueryError", e.to_string()))?
        else {
            return Ok(None);
        };

        let item_rows = sqlx::query(
            r#"SELECT
                oi.id,
                oi.product_id,
                oi.sku,
                oi.product_name,
                oi.quantity,
                oi.unit_price,
                oi.line_total
            FROM orders.order_items oi
            WHERE oi.order_id = $1
            ORDER BY oi.sku ASC"#,
        )
        .bind(order_id)
        .fetch_all(&self.pool)
        .await
        .map_err(|e| AppError::failure("Orders.QueryError", e.to_string()))?;

        let items = item_rows
            .into_iter()
            .map(|r| OrderItemResponse {
                id: r.get("id"),
                product_id: r.get("product_id"),
                sku: r.get("sku"),
                product_name: r.get("product_name"),
                quantity: r.get("quantity"),
                unit_price: r.get("unit_price"),
                line_total: r.get("line_total"),
            })
            .collect();

        Ok(Some(map_order_response(&head, items)))
    }

    async fn get_orders(
        &self,
        customer_id: Option<Uuid>,
        status: Option<&str>,
        page: i32,
        page_size: i32,
    ) -> OrbitResult<PagedList<OrderResponse>> {
        let offset = (page - 1) * page_size;
        let total_count: i32 = sqlx::query_scalar(
            r#"SELECT COUNT(*)::int
               FROM orders.orders o
               WHERE ($1::uuid IS NULL OR o.customer_id = $1)
                 AND ($2::text IS NULL OR o.status = $2)"#,
        )
        .bind(customer_id)
        .bind(status)
        .fetch_one(&self.pool)
        .await
        .map_err(|e| AppError::failure("Orders.QueryError", e.to_string()))?;

        let heads = sqlx::query(
            r#"SELECT
                o.id,
                o.order_number,
                o.customer_id,
                o.customer_name,
                o.customer_email,
                o.shipping_street,
                o.shipping_city,
                o.shipping_country,
                o.shipping_postal_code,
                o.currency,
                o.total_amount,
                o.status,
                o.carrier,
                o.tracking_code,
                o.rejection_reason,
                o.cancellation_reason,
                o.created_at_utc,
                o.updated_at_utc
            FROM orders.orders o
            WHERE ($1::uuid IS NULL OR o.customer_id = $1)
              AND ($2::text IS NULL OR o.status = $2)
            ORDER BY o.created_at_utc DESC
            LIMIT $3 OFFSET $4"#,
        )
        .bind(customer_id)
        .bind(status)
        .bind(page_size as i64)
        .bind(offset as i64)
        .fetch_all(&self.pool)
        .await
        .map_err(|e| AppError::failure("Orders.QueryError", e.to_string()))?;

        if heads.is_empty() {
            return Ok(PagedList::new(Vec::new(), page, page_size, total_count));
        }

        let order_ids: Vec<Uuid> = heads.iter().map(|h| h.get("id")).collect();
        let item_rows = sqlx::query(
            r#"SELECT
                oi.order_id,
                oi.id,
                oi.product_id,
                oi.sku,
                oi.product_name,
                oi.quantity,
                oi.unit_price,
                oi.line_total
            FROM orders.order_items oi
            WHERE oi.order_id = ANY($1)
            ORDER BY oi.sku ASC"#,
        )
        .bind(&order_ids)
        .fetch_all(&self.pool)
        .await
        .map_err(|e| AppError::failure("Orders.QueryError", e.to_string()))?;

        let mut items_by_order: HashMap<Uuid, Vec<OrderItemResponse>> = HashMap::new();
        for r in item_rows {
            let parent_id: Uuid = r.get("order_id");
            items_by_order
                .entry(parent_id)
                .or_default()
                .push(OrderItemResponse {
                    id: r.get("id"),
                    product_id: r.get("product_id"),
                    sku: r.get("sku"),
                    product_name: r.get("product_name"),
                    quantity: r.get("quantity"),
                    unit_price: r.get("unit_price"),
                    line_total: r.get("line_total"),
                });
        }

        let responses = heads
            .iter()
            .map(|h| {
                let id: Uuid = h.get("id");
                let items = items_by_order.remove(&id).unwrap_or_default();
                map_order_response(h, items)
            })
            .collect();

        Ok(PagedList::new(responses, page, page_size, total_count))
    }

    async fn get_overview(&self) -> OrbitResult<OrdersOverviewResponse> {
        let row = sqlx::query(
            r#"SELECT
                COUNT(*)::int AS total_orders,
                COUNT(*) FILTER (WHERE status = 'PendingStock')::int AS pending_stock_count,
                COUNT(*) FILTER (WHERE status = 'Confirmed')::int AS confirmed_count,
                COUNT(*) FILTER (WHERE status = 'Shipped')::int AS shipped_count,
                COUNT(*) FILTER (WHERE status = 'Delivered')::int AS delivered_count,
                COUNT(*) FILTER (WHERE status IN ('StockRejected', 'Cancelled'))::int AS rejected_or_cancelled_count,
                COALESCE(SUM(total_amount) FILTER (WHERE status IN ('Confirmed', 'Shipped', 'Delivered')), 0::numeric) AS confirmed_revenue
            FROM orders.orders"#,
        )
        .fetch_one(&self.pool)
        .await
        .map_err(|e| AppError::failure("Orders.OverviewQueryError", e.to_string()))?;

        Ok(OrdersOverviewResponse {
            total_orders: row.get("total_orders"),
            pending_stock_count: row.get("pending_stock_count"),
            confirmed_count: row.get("confirmed_count"),
            shipped_count: row.get("shipped_count"),
            delivered_count: row.get("delivered_count"),
            rejected_or_cancelled_count: row.get("rejected_or_cancelled_count"),
            confirmed_revenue: row.get("confirmed_revenue"),
        })
    }
}

fn map_order_response(
    head: &sqlx::postgres::PgRow,
    items: Vec<OrderItemResponse>,
) -> OrderResponse {
    OrderResponse {
        id: head.get("id"),
        order_number: head.get("order_number"),
        customer_id: head.get("customer_id"),
        customer_name: head.get("customer_name"),
        customer_email: head.get("customer_email"),
        shipping_street: head.get("shipping_street"),
        shipping_city: head.get("shipping_city"),
        shipping_country: head.get("shipping_country"),
        shipping_postal_code: head.get("shipping_postal_code"),
        currency: head.get("currency"),
        total_amount: head.get("total_amount"),
        status: head.get("status"),
        carrier: head.get("carrier"),
        tracking_code: head.get("tracking_code"),
        rejection_reason: head.get("rejection_reason"),
        cancellation_reason: head.get("cancellation_reason"),
        created_at_utc: head.get("created_at_utc"),
        updated_at_utc: head.get("updated_at_utc"),
        items,
    }
}

struct OrdersOutboxDispatcher {
    api: Arc<OrdersModuleApi>,
}

#[async_trait]
impl ModuleOutboxDispatcher for OrdersOutboxDispatcher {
    fn handlers_for(&self, event_type: &str) -> Vec<&'static str> {
        match event_type {
            OrderPlacedDomainEvent::EVENT_TYPE => vec!["OrderPlacedDomainEventHandler"],
            OrderCancelledDomainEvent::EVENT_TYPE => vec!["OrderCancelledDomainEventHandler"],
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
            "OrderPlacedDomainEventHandler" => {
                let ev: OrderPlacedDomainEvent = serde_json::from_value(content.clone())
                    .map_err(|e| AppError::failure("Outbox.Deserialize", e.to_string()))?;
                self.api
                    .on_order_placed_domain_event(event_id, occurred_on_utc, ev)
                    .await
            }
            "OrderCancelledDomainEventHandler" => {
                let ev: OrderCancelledDomainEvent = serde_json::from_value(content.clone())
                    .map_err(|e| AppError::failure("Outbox.Deserialize", e.to_string()))?;
                self.api
                    .on_order_cancelled_domain_event(event_id, occurred_on_utc, ev)
                    .await
            }
            _ => Ok(()),
        }
    }
}

struct UserRegisteredConsumer {
    api: Arc<OrdersModuleApi>,
}

#[async_trait]
impl TypedIntegrationEventHandler<UserRegisteredIntegrationEvent> for UserRegisteredConsumer {
    async fn handle(&self, event: UserRegisteredIntegrationEvent) -> Result<(), String> {
        self.api
            .handle_user_registered(event)
            .await
            .map_err(|e| e.to_string())
    }
}

struct UserProfileUpdatedConsumer {
    api: Arc<OrdersModuleApi>,
}

#[async_trait]
impl TypedIntegrationEventHandler<UserProfileUpdatedIntegrationEvent>
    for UserProfileUpdatedConsumer
{
    async fn handle(&self, event: UserProfileUpdatedIntegrationEvent) -> Result<(), String> {
        self.api
            .handle_user_profile_updated(event)
            .await
            .map_err(|e| e.to_string())
    }
}

struct OrderStockReservedConsumer {
    api: Arc<OrdersModuleApi>,
}

#[async_trait]
impl TypedIntegrationEventHandler<OrderStockReservedIntegrationEvent>
    for OrderStockReservedConsumer
{
    async fn handle(&self, event: OrderStockReservedIntegrationEvent) -> Result<(), String> {
        self.api
            .handle_order_stock_reserved(event)
            .await
            .map_err(|e| e.to_string())
    }
}

struct OrderStockRejectedConsumer {
    api: Arc<OrdersModuleApi>,
}

#[async_trait]
impl TypedIntegrationEventHandler<OrderStockRejectedIntegrationEvent>
    for OrderStockRejectedConsumer
{
    async fn handle(&self, event: OrderStockRejectedIntegrationEvent) -> Result<(), String> {
        self.api
            .handle_order_stock_rejected(event)
            .await
            .map_err(|e| e.to_string())
    }
}

struct ShipmentDispatchedOrdersConsumer {
    api: Arc<OrdersModuleApi>,
}

#[async_trait]
impl TypedIntegrationEventHandler<ShipmentDispatchedIntegrationEvent>
    for ShipmentDispatchedOrdersConsumer
{
    async fn handle(&self, event: ShipmentDispatchedIntegrationEvent) -> Result<(), String> {
        self.api
            .handle_shipment_dispatched(event)
            .await
            .map_err(|e| e.to_string())
    }
}

struct ShipmentDeliveredOrdersConsumer {
    api: Arc<OrdersModuleApi>,
}

#[async_trait]
impl TypedIntegrationEventHandler<ShipmentDeliveredIntegrationEvent>
    for ShipmentDeliveredOrdersConsumer
{
    async fn handle(&self, event: ShipmentDeliveredIntegrationEvent) -> Result<(), String> {
        self.api
            .handle_shipment_delivered(event)
            .await
            .map_err(|e| e.to_string())
    }
}

pub struct OrdersModuleRuntime {
    pub api: Arc<OrdersModuleApi>,
    pub schema_descriptor: RegisteredModuleSchema,
    pub outbox_handle: JoinHandle<()>,
}

pub struct OrdersModuleBuilder {
    pool: PgPool,
    wakeup: OutboxWakeupSignal,
    pub api: Arc<OrdersModuleApi>,
    span_sink: Option<Arc<dyn SpanSink>>,
}

impl OrdersModuleBuilder {
    pub fn new(
        pool: PgPool,
        catalog_public_api: Arc<dyn CatalogPublicApi>,
        clock: Arc<dyn DateTimeProvider>,
        event_bus: Arc<dyn EventBus>,
        span_sink: Option<Arc<dyn SpanSink>>,
    ) -> Self {
        let wakeup = OutboxWakeupSignal::new();
        let repo = Arc::new(PgOrdersRepository {
            pool: pool.clone(),
            wakeup: wakeup.clone(),
        });
        let read_repo = Arc::new(PgOrdersReadRepository { pool: pool.clone() });
        let api = Arc::new(OrdersModuleApi::new(
            repo,
            read_repo,
            catalog_public_api,
            clock,
            event_bus,
        ));
        Self {
            pool,
            wakeup,
            api,
            span_sink,
        }
    }

    pub fn register_subscriptions(&self, registrar: &mut SubscriptionRegistrar) {
        registrar.subscribe::<UserRegisteredIntegrationEvent, _>(
            "orders.user-registered",
            "IdempotentUserRegisteredIntegrationEventHandler",
            IdempotentInboxHandler::new(
                self.pool.clone(),
                MESSAGING_SQL,
                self.wakeup.clone(),
                "Orders.UserRegisteredIntegrationEventHandler",
                Arc::new(UserRegisteredConsumer {
                    api: Arc::clone(&self.api),
                }),
                self.span_sink.clone(),
            ),
        );
        registrar.subscribe::<UserProfileUpdatedIntegrationEvent, _>(
            "orders.user-profile-updated",
            "IdempotentUserProfileUpdatedIntegrationEventHandler",
            IdempotentInboxHandler::new(
                self.pool.clone(),
                MESSAGING_SQL,
                self.wakeup.clone(),
                "Orders.UserProfileUpdatedIntegrationEventHandler",
                Arc::new(UserProfileUpdatedConsumer {
                    api: Arc::clone(&self.api),
                }),
                self.span_sink.clone(),
            ),
        );
        registrar.subscribe::<OrderStockReservedIntegrationEvent, _>(
            "orders.order-stock-reserved",
            "IdempotentOrderStockReservedIntegrationEventHandler",
            IdempotentInboxHandler::new(
                self.pool.clone(),
                MESSAGING_SQL,
                self.wakeup.clone(),
                "Orders.OrderStockReservedIntegrationEventHandler",
                Arc::new(OrderStockReservedConsumer {
                    api: Arc::clone(&self.api),
                }),
                self.span_sink.clone(),
            ),
        );
        registrar.subscribe::<OrderStockRejectedIntegrationEvent, _>(
            "orders.order-stock-rejected",
            "IdempotentOrderStockRejectedIntegrationEventHandler",
            IdempotentInboxHandler::new(
                self.pool.clone(),
                MESSAGING_SQL,
                self.wakeup.clone(),
                "Orders.OrderStockRejectedIntegrationEventHandler",
                Arc::new(OrderStockRejectedConsumer {
                    api: Arc::clone(&self.api),
                }),
                self.span_sink.clone(),
            ),
        );
        registrar.subscribe::<ShipmentDispatchedIntegrationEvent, _>(
            "orders.shipment-dispatched",
            "IdempotentShipmentDispatchedIntegrationEventHandler",
            IdempotentInboxHandler::new(
                self.pool.clone(),
                MESSAGING_SQL,
                self.wakeup.clone(),
                "Orders.ShipmentDispatchedIntegrationEventHandler",
                Arc::new(ShipmentDispatchedOrdersConsumer {
                    api: Arc::clone(&self.api),
                }),
                self.span_sink.clone(),
            ),
        );
        registrar.subscribe::<ShipmentDeliveredIntegrationEvent, _>(
            "orders.shipment-delivered",
            "IdempotentShipmentDeliveredIntegrationEventHandler",
            IdempotentInboxHandler::new(
                self.pool.clone(),
                MESSAGING_SQL,
                self.wakeup.clone(),
                "Orders.ShipmentDeliveredIntegrationEventHandler",
                Arc::new(ShipmentDeliveredOrdersConsumer {
                    api: Arc::clone(&self.api),
                }),
                self.span_sink.clone(),
            ),
        );
    }

    pub fn start_outbox(self, outbox_tracker: Arc<OutboxActivityTracker>) -> OrdersModuleRuntime {
        let dispatcher = Arc::new(OrdersOutboxDispatcher {
            api: Arc::clone(&self.api),
        });
        let outbox_handle = spawn_module_outbox_processor(
            self.pool,
            MESSAGING_SQL,
            self.wakeup,
            outbox_tracker,
            dispatcher,
            self.span_sink,
        );
        OrdersModuleRuntime {
            api: self.api,
            schema_descriptor: RegisteredModuleSchema {
                module_name: "Orders".into(),
                schema_name: "orders".into(),
                db_context: "OrdersDbContext".into(),
            },
            outbox_handle,
        }
    }
}
