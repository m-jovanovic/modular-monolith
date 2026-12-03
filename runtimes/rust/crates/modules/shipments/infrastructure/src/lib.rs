use std::collections::HashMap;
use std::sync::atomic::Ordering;
use std::sync::Arc;

use async_trait::async_trait;
use chrono::{DateTime, Utc};
use orbit_common_application::{DateTimeProvider, EventBus, SpanSink};
use orbit_common_domain::{AppError, DomainEventEnvelope, OrbitResult};
use orbit_common_event_bus::{SubscriptionRegistrar, TypedIntegrationEventHandler};
use orbit_common_infrastructure::{
    define_module_messaging_sql, insert_outbox_events_in_tx, spawn_module_outbox_processor,
    try_active_module_tx, IdempotentInboxHandler, ModuleMessagingSql, ModuleOutboxDispatcher,
    OutboxActivityTracker, OutboxWakeupSignal, RegisteredModuleSchema,
};
use orbit_inventory_integration_events::OrderStockReservedIntegrationEvent;
use orbit_orders_integration_events::OrderCancelledIntegrationEvent;
use orbit_shipments_application::{
    ShipmentItemResponse, ShipmentResponse, ShipmentsModuleApi, ShipmentsReadRepository,
    ShipmentsRepository,
};
use orbit_shipments_domain::{
    Shipment, ShipmentDeliveredDomainEvent, ShipmentDispatchedDomainEvent, ShipmentItem,
    ShipmentStatus,
};
use sqlx::{PgPool, Postgres, Row, Transaction};
use tokio::task::JoinHandle;
use uuid::Uuid;

const MESSAGING_SQL: ModuleMessagingSql =
    define_module_messaging_sql!("shipments", "ShipmentsDbContext");

const MIGRATION_STATEMENTS: &[&str] = &[
    "CREATE SCHEMA IF NOT EXISTS shipments",
    r#"CREATE TABLE IF NOT EXISTS shipments.schema_migrations (
        version varchar(150) PRIMARY KEY,
        applied_at_utc timestamptz NOT NULL DEFAULT now()
    )"#,
    r#"CREATE TABLE IF NOT EXISTS shipments.outbox_messages (
        id uuid PRIMARY KEY,
        type varchar(300) NOT NULL,
        content jsonb NOT NULL,
        trace_parent varchar(128) NULL,
        occurred_on_utc timestamptz NOT NULL,
        processed_on_utc timestamptz NULL,
        error varchar(2000) NULL
    )"#,
    r#"CREATE INDEX IF NOT EXISTS ix_outbox_messages_processed_on_utc_occurred_on_utc
        ON shipments.outbox_messages (processed_on_utc, occurred_on_utc)"#,
    r#"CREATE TABLE IF NOT EXISTS shipments.outbox_message_consumers (
        outbox_message_id uuid NOT NULL,
        name varchar(500) NOT NULL,
        PRIMARY KEY (outbox_message_id, name)
    )"#,
    r#"CREATE TABLE IF NOT EXISTS shipments.inbox_messages (
        id uuid PRIMARY KEY,
        type varchar(300) NOT NULL,
        content jsonb NOT NULL,
        occurred_on_utc timestamptz NOT NULL,
        processed_on_utc timestamptz NOT NULL
    )"#,
    r#"CREATE TABLE IF NOT EXISTS shipments.inbox_message_consumers (
        inbox_message_id uuid NOT NULL,
        name varchar(500) NOT NULL,
        PRIMARY KEY (inbox_message_id, name)
    )"#,
    r#"CREATE TABLE IF NOT EXISTS shipments.shipments (
        id uuid PRIMARY KEY,
        shipment_number varchar(40) NOT NULL,
        order_id uuid NOT NULL,
        order_number varchar(40) NOT NULL,
        recipient_name varchar(200) NOT NULL,
        shipping_street varchar(250) NOT NULL,
        shipping_city varchar(100) NOT NULL,
        shipping_country varchar(100) NOT NULL,
        shipping_postal_code varchar(30) NOT NULL,
        status varchar(30) NOT NULL,
        carrier varchar(80) NULL,
        tracking_code varchar(80) NULL,
        created_at_utc timestamptz NOT NULL,
        updated_at_utc timestamptz NOT NULL,
        dispatched_at_utc timestamptz NULL,
        delivered_at_utc timestamptz NULL
    )"#,
    "CREATE UNIQUE INDEX IF NOT EXISTS ix_shipments_shipment_number ON shipments.shipments (shipment_number)",
    "CREATE UNIQUE INDEX IF NOT EXISTS ix_shipments_order_id ON shipments.shipments (order_id)",
    "CREATE INDEX IF NOT EXISTS ix_shipments_status ON shipments.shipments (status)",
    r#"CREATE TABLE IF NOT EXISTS shipments.shipment_items (
        id uuid PRIMARY KEY,
        shipment_id uuid NOT NULL REFERENCES shipments.shipments(id) ON DELETE CASCADE,
        product_id uuid NOT NULL,
        sku varchar(40) NOT NULL,
        product_name varchar(200) NOT NULL,
        quantity integer NOT NULL
    )"#,
    "CREATE INDEX IF NOT EXISTS ix_shipment_items_shipment_id ON shipments.shipment_items (shipment_id)",
];

pub async fn migrate_shipments_schema(pool: &PgPool) -> Result<(), String> {
    for stmt in MIGRATION_STATEMENTS {
        sqlx::query(stmt)
            .execute(pool)
            .await
            .map_err(|e| format!("Shipments DDL failed: {e}"))?;
    }
    sqlx::query(
        "INSERT INTO shipments.schema_migrations (version) VALUES ('20261202105313_InitialCreate') ON CONFLICT (version) DO NOTHING",
    )
    .execute(pool)
    .await
    .map_err(|e| format!("Shipments schema_migrations insert failed: {e}"))?;
    Ok(())
}

struct PgShipmentsRepository {
    pool: PgPool,
    wakeup: OutboxWakeupSignal,
}

#[async_trait]
impl ShipmentsRepository for PgShipmentsRepository {
    async fn get_by_id(&self, id: Uuid) -> OrbitResult<Option<Shipment>> {
        let head_sql = r#"SELECT id, shipment_number, order_id, order_number, recipient_name,
                                 shipping_street, shipping_city, shipping_country, shipping_postal_code,
                                 status, carrier, tracking_code, created_at_utc, updated_at_utc,
                                 dispatched_at_utc, delivered_at_utc
                          FROM shipments.shipments
                          WHERE id = $1"#;
        let items_sql = r#"SELECT id, shipment_id, product_id, sku, product_name, quantity
                           FROM shipments.shipment_items
                           WHERE shipment_id = $1
                           ORDER BY sku ASC"#;

        if let Some(shared) = try_active_module_tx("shipments") {
            let mut guard = shared.tx.lock().await;
            let tx = guard
                .as_mut()
                .ok_or_else(|| AppError::failure("Shipments.TxClosed", "Active tx missing"))?;
            let Some(head) = sqlx::query(head_sql)
                .bind(id)
                .fetch_optional(&mut **tx)
                .await
                .map_err(|e| AppError::failure("Shipments.DbError", e.to_string()))?
            else {
                return Ok(None);
            };
            let item_rows = sqlx::query(items_sql)
                .bind(id)
                .fetch_all(&mut **tx)
                .await
                .map_err(|e| AppError::failure("Shipments.DbError", e.to_string()))?;
            return Ok(Some(map_shipment(&head, item_rows)));
        }

        let Some(head) = sqlx::query(head_sql)
            .bind(id)
            .fetch_optional(&self.pool)
            .await
            .map_err(|e| AppError::failure("Shipments.DbError", e.to_string()))?
        else {
            return Ok(None);
        };
        let item_rows = sqlx::query(items_sql)
            .bind(id)
            .fetch_all(&self.pool)
            .await
            .map_err(|e| AppError::failure("Shipments.DbError", e.to_string()))?;
        Ok(Some(map_shipment(&head, item_rows)))
    }

    async fn get_by_order_id(&self, order_id: Uuid) -> OrbitResult<Option<Shipment>> {
        let head_sql = r#"SELECT id, shipment_number, order_id, order_number, recipient_name,
                                 shipping_street, shipping_city, shipping_country, shipping_postal_code,
                                 status, carrier, tracking_code, created_at_utc, updated_at_utc,
                                 dispatched_at_utc, delivered_at_utc
                          FROM shipments.shipments
                          WHERE order_id = $1"#;
        let items_sql = r#"SELECT id, shipment_id, product_id, sku, product_name, quantity
                           FROM shipments.shipment_items
                           WHERE shipment_id = $1
                           ORDER BY sku ASC"#;

        if let Some(shared) = try_active_module_tx("shipments") {
            let mut guard = shared.tx.lock().await;
            let tx = guard
                .as_mut()
                .ok_or_else(|| AppError::failure("Shipments.TxClosed", "Active tx missing"))?;
            let Some(head) = sqlx::query(head_sql)
                .bind(order_id)
                .fetch_optional(&mut **tx)
                .await
                .map_err(|e| AppError::failure("Shipments.DbError", e.to_string()))?
            else {
                return Ok(None);
            };
            let shipment_id: Uuid = head.get("id");
            let item_rows = sqlx::query(items_sql)
                .bind(shipment_id)
                .fetch_all(&mut **tx)
                .await
                .map_err(|e| AppError::failure("Shipments.DbError", e.to_string()))?;
            return Ok(Some(map_shipment(&head, item_rows)));
        }

        let Some(head) = sqlx::query(head_sql)
            .bind(order_id)
            .fetch_optional(&self.pool)
            .await
            .map_err(|e| AppError::failure("Shipments.DbError", e.to_string()))?
        else {
            return Ok(None);
        };
        let shipment_id: Uuid = head.get("id");
        let item_rows = sqlx::query(items_sql)
            .bind(shipment_id)
            .fetch_all(&self.pool)
            .await
            .map_err(|e| AppError::failure("Shipments.DbError", e.to_string()))?;
        Ok(Some(map_shipment(&head, item_rows)))
    }

    async fn insert(&self, shipment: &Shipment) -> OrbitResult<()> {
        if let Some(shared) = try_active_module_tx("shipments") {
            let mut guard = shared.tx.lock().await;
            let tx = guard
                .as_mut()
                .ok_or_else(|| AppError::failure("Shipments.TxClosed", "Active tx missing"))?;
            write_shipment_insert(tx, shipment).await?;
            return Ok(());
        }

        let mut tx = self
            .pool
            .begin()
            .await
            .map_err(|e| AppError::failure("Shipments.BeginTx", e.to_string()))?;
        write_shipment_insert(&mut tx, shipment).await?;
        tx.commit()
            .await
            .map_err(|e| AppError::failure("Shipments.CommitTx", e.to_string()))?;
        Ok(())
    }

    async fn update(
        &self,
        shipment: &Shipment,
        events: &[DomainEventEnvelope],
    ) -> OrbitResult<()> {
        if let Some(shared) = try_active_module_tx("shipments") {
            let mut guard = shared.tx.lock().await;
            let tx = guard
                .as_mut()
                .ok_or_else(|| AppError::failure("Shipments.TxClosed", "Active tx missing"))?;
            write_shipment_update(tx, shipment).await?;
            if insert_outbox_events_in_tx(tx, &MESSAGING_SQL, events).await? {
                shared.wrote_outbox.store(true, Ordering::SeqCst);
            }
            return Ok(());
        }

        let mut tx = self
            .pool
            .begin()
            .await
            .map_err(|e| AppError::failure("Shipments.BeginTx", e.to_string()))?;
        write_shipment_update(&mut tx, shipment).await?;
        let wrote = insert_outbox_events_in_tx(&mut tx, &MESSAGING_SQL, events).await?;
        tx.commit()
            .await
            .map_err(|e| AppError::failure("Shipments.CommitTx", e.to_string()))?;
        if wrote {
            self.wakeup.pulse();
        }
        Ok(())
    }
}

fn map_shipment(head: &sqlx::postgres::PgRow, item_rows: Vec<sqlx::postgres::PgRow>) -> Shipment {
    let status_raw: String = head.get("status");
    let items = item_rows
        .into_iter()
        .map(|ir| ShipmentItem {
            id: ir.get("id"),
            shipment_id: ir.get("shipment_id"),
            product_id: ir.get("product_id"),
            sku: ir.get("sku"),
            product_name: ir.get("product_name"),
            quantity: ir.get("quantity"),
        })
        .collect();

    Shipment::rehydrate(
        head.get("id"),
        head.get("shipment_number"),
        head.get("order_id"),
        head.get("order_number"),
        head.get("recipient_name"),
        head.get("shipping_street"),
        head.get("shipping_city"),
        head.get("shipping_country"),
        head.get("shipping_postal_code"),
        ShipmentStatus::parse(&status_raw),
        head.get("carrier"),
        head.get("tracking_code"),
        head.get("created_at_utc"),
        head.get("updated_at_utc"),
        head.get("dispatched_at_utc"),
        head.get("delivered_at_utc"),
        items,
    )
}

async fn write_shipment_insert(
    tx: &mut Transaction<'_, Postgres>,
    shipment: &Shipment,
) -> OrbitResult<()> {
    let inserted = sqlx::query(
        r#"INSERT INTO shipments.shipments (
            id, shipment_number, order_id, order_number, recipient_name,
            shipping_street, shipping_city, shipping_country, shipping_postal_code,
            status, carrier, tracking_code, created_at_utc, updated_at_utc,
            dispatched_at_utc, delivered_at_utc
        ) VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $11, $12, $13, $14, $15, $16)
        ON CONFLICT (order_id) DO NOTHING"#,
    )
    .bind(shipment.id)
    .bind(&shipment.shipment_number)
    .bind(shipment.order_id)
    .bind(&shipment.order_number)
    .bind(&shipment.recipient_name)
    .bind(&shipment.shipping_street)
    .bind(&shipment.shipping_city)
    .bind(&shipment.shipping_country)
    .bind(&shipment.shipping_postal_code)
    .bind(shipment.status.as_str())
    .bind(&shipment.carrier)
    .bind(&shipment.tracking_code)
    .bind(shipment.created_at_utc)
    .bind(shipment.updated_at_utc)
    .bind(shipment.dispatched_at_utc)
    .bind(shipment.delivered_at_utc)
    .execute(&mut **tx)
    .await
    .map_err(|e| AppError::failure("Shipments.InsertFailed", e.to_string()))?;

    if inserted.rows_affected() > 0 {
        for item in &shipment.items {
            sqlx::query(
                r#"INSERT INTO shipments.shipment_items (
                    id, shipment_id, product_id, sku, product_name, quantity
                ) VALUES ($1, $2, $3, $4, $5, $6)"#,
            )
            .bind(item.id)
            .bind(item.shipment_id)
            .bind(item.product_id)
            .bind(&item.sku)
            .bind(&item.product_name)
            .bind(item.quantity)
            .execute(&mut **tx)
            .await
            .map_err(|e| AppError::failure("Shipments.ItemInsertFailed", e.to_string()))?;
        }
    }
    Ok(())
}

async fn write_shipment_update(
    tx: &mut Transaction<'_, Postgres>,
    shipment: &Shipment,
) -> OrbitResult<()> {
    sqlx::query(
        r#"UPDATE shipments.shipments
           SET status = $2,
               carrier = $3,
               tracking_code = $4,
               updated_at_utc = $5,
               dispatched_at_utc = $6,
               delivered_at_utc = $7
           WHERE id = $1"#,
    )
    .bind(shipment.id)
    .bind(shipment.status.as_str())
    .bind(&shipment.carrier)
    .bind(&shipment.tracking_code)
    .bind(shipment.updated_at_utc)
    .bind(shipment.dispatched_at_utc)
    .bind(shipment.delivered_at_utc)
    .execute(&mut **tx)
    .await
    .map_err(|e| AppError::failure("Shipments.UpdateFailed", e.to_string()))?;
    Ok(())
}

struct PgShipmentsReadRepository {
    pool: PgPool,
}

#[async_trait]
impl ShipmentsReadRepository for PgShipmentsReadRepository {
    async fn get_shipments(&self, status: Option<&str>) -> OrbitResult<Vec<ShipmentResponse>> {
        let heads = sqlx::query(
            r#"SELECT
                s.id,
                s.shipment_number,
                s.order_id,
                s.order_number,
                s.recipient_name,
                s.shipping_street,
                s.shipping_city,
                s.shipping_country,
                s.shipping_postal_code,
                s.status,
                s.carrier,
                s.tracking_code,
                s.created_at_utc,
                s.dispatched_at_utc,
                s.delivered_at_utc
            FROM shipments.shipments s
            WHERE ($1::text IS NULL OR s.status = $1)
            ORDER BY s.created_at_utc DESC
            LIMIT 100"#,
        )
        .bind(status)
        .fetch_all(&self.pool)
        .await
        .map_err(|e| AppError::failure("Shipments.QueryError", e.to_string()))?;

        if heads.is_empty() {
            return Ok(Vec::new());
        }

        let shipment_ids: Vec<Uuid> = heads.iter().map(|h| h.get("id")).collect();
        let item_rows = sqlx::query(
            r#"SELECT
                si.shipment_id,
                si.id,
                si.product_id,
                si.sku,
                si.product_name,
                si.quantity
            FROM shipments.shipment_items si
            WHERE si.shipment_id = ANY($1)
            ORDER BY si.sku ASC"#,
        )
        .bind(&shipment_ids)
        .fetch_all(&self.pool)
        .await
        .map_err(|e| AppError::failure("Shipments.QueryError", e.to_string()))?;

        let mut items_by_shipment: HashMap<Uuid, Vec<ShipmentItemResponse>> = HashMap::new();
        for r in item_rows {
            let parent_id: Uuid = r.get("shipment_id");
            items_by_shipment
                .entry(parent_id)
                .or_default()
                .push(ShipmentItemResponse {
                    id: r.get("id"),
                    product_id: r.get("product_id"),
                    sku: r.get("sku"),
                    product_name: r.get("product_name"),
                    quantity: r.get("quantity"),
                });
        }

        Ok(heads
            .iter()
            .map(|h| {
                let id: Uuid = h.get("id");
                let items = items_by_shipment.remove(&id).unwrap_or_default();
                map_shipment_response(h, items)
            })
            .collect())
    }

    async fn get_shipment_by_id(&self, shipment_id: Uuid) -> OrbitResult<Option<ShipmentResponse>> {
        let Some(head) = sqlx::query(
            r#"SELECT
                s.id,
                s.shipment_number,
                s.order_id,
                s.order_number,
                s.recipient_name,
                s.shipping_street,
                s.shipping_city,
                s.shipping_country,
                s.shipping_postal_code,
                s.status,
                s.carrier,
                s.tracking_code,
                s.created_at_utc,
                s.dispatched_at_utc,
                s.delivered_at_utc
            FROM shipments.shipments s
            WHERE s.id = $1"#,
        )
        .bind(shipment_id)
        .fetch_optional(&self.pool)
        .await
        .map_err(|e| AppError::failure("Shipments.QueryError", e.to_string()))?
        else {
            return Ok(None);
        };

        let item_rows = sqlx::query(
            r#"SELECT
                si.id,
                si.product_id,
                si.sku,
                si.product_name,
                si.quantity
            FROM shipments.shipment_items si
            WHERE si.shipment_id = $1
            ORDER BY si.sku ASC"#,
        )
        .bind(shipment_id)
        .fetch_all(&self.pool)
        .await
        .map_err(|e| AppError::failure("Shipments.QueryError", e.to_string()))?;

        let items = item_rows
            .into_iter()
            .map(|r| ShipmentItemResponse {
                id: r.get("id"),
                product_id: r.get("product_id"),
                sku: r.get("sku"),
                product_name: r.get("product_name"),
                quantity: r.get("quantity"),
            })
            .collect();

        Ok(Some(map_shipment_response(&head, items)))
    }
}

fn map_shipment_response(
    head: &sqlx::postgres::PgRow,
    items: Vec<ShipmentItemResponse>,
) -> ShipmentResponse {
    ShipmentResponse {
        id: head.get("id"),
        shipment_number: head.get("shipment_number"),
        order_id: head.get("order_id"),
        order_number: head.get("order_number"),
        recipient_name: head.get("recipient_name"),
        shipping_street: head.get("shipping_street"),
        shipping_city: head.get("shipping_city"),
        shipping_country: head.get("shipping_country"),
        shipping_postal_code: head.get("shipping_postal_code"),
        status: head.get("status"),
        carrier: head.get("carrier"),
        tracking_code: head.get("tracking_code"),
        created_at_utc: head.get("created_at_utc"),
        dispatched_at_utc: head.get("dispatched_at_utc"),
        delivered_at_utc: head.get("delivered_at_utc"),
        items,
    }
}

struct ShipmentsOutboxDispatcher {
    api: Arc<ShipmentsModuleApi>,
}

#[async_trait]
impl ModuleOutboxDispatcher for ShipmentsOutboxDispatcher {
    fn handlers_for(&self, event_type: &str) -> Vec<&'static str> {
        match event_type {
            ShipmentDispatchedDomainEvent::EVENT_TYPE => {
                vec!["ShipmentDispatchedDomainEventHandler"]
            }
            ShipmentDeliveredDomainEvent::EVENT_TYPE => {
                vec!["ShipmentDeliveredDomainEventHandler"]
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
            "ShipmentDispatchedDomainEventHandler" => {
                let ev: ShipmentDispatchedDomainEvent = serde_json::from_value(content.clone())
                    .map_err(|e| AppError::failure("Outbox.Deserialize", e.to_string()))?;
                self.api
                    .on_shipment_dispatched_domain_event(event_id, occurred_on_utc, ev)
                    .await
            }
            "ShipmentDeliveredDomainEventHandler" => {
                let ev: ShipmentDeliveredDomainEvent = serde_json::from_value(content.clone())
                    .map_err(|e| AppError::failure("Outbox.Deserialize", e.to_string()))?;
                self.api
                    .on_shipment_delivered_domain_event(event_id, occurred_on_utc, ev)
                    .await
            }
            _ => Ok(()),
        }
    }
}

struct OrderStockReservedShipmentsConsumer {
    api: Arc<ShipmentsModuleApi>,
}

#[async_trait]
impl TypedIntegrationEventHandler<OrderStockReservedIntegrationEvent>
    for OrderStockReservedShipmentsConsumer
{
    async fn handle(&self, event: OrderStockReservedIntegrationEvent) -> Result<(), String> {
        self.api
            .handle_order_stock_reserved(event)
            .await
            .map_err(|e| e.to_string())
    }
}

struct OrderCancelledShipmentsConsumer {
    api: Arc<ShipmentsModuleApi>,
}

#[async_trait]
impl TypedIntegrationEventHandler<OrderCancelledIntegrationEvent>
    for OrderCancelledShipmentsConsumer
{
    async fn handle(&self, event: OrderCancelledIntegrationEvent) -> Result<(), String> {
        self.api
            .handle_order_cancelled(event)
            .await
            .map_err(|e| e.to_string())
    }
}

pub struct ShipmentsModuleRuntime {
    pub api: Arc<ShipmentsModuleApi>,
    pub schema_descriptor: RegisteredModuleSchema,
    pub outbox_handle: JoinHandle<()>,
}

pub struct ShipmentsModuleBuilder {
    pool: PgPool,
    wakeup: OutboxWakeupSignal,
    pub api: Arc<ShipmentsModuleApi>,
    span_sink: Option<Arc<dyn SpanSink>>,
}

impl ShipmentsModuleBuilder {
    pub fn new(
        pool: PgPool,
        clock: Arc<dyn DateTimeProvider>,
        event_bus: Arc<dyn EventBus>,
        span_sink: Option<Arc<dyn SpanSink>>,
    ) -> Self {
        let wakeup = OutboxWakeupSignal::new();
        let repo = Arc::new(PgShipmentsRepository {
            pool: pool.clone(),
            wakeup: wakeup.clone(),
        });
        let read_repo = Arc::new(PgShipmentsReadRepository { pool: pool.clone() });
        let api = Arc::new(ShipmentsModuleApi::new(repo, read_repo, clock, event_bus));
        Self {
            pool,
            wakeup,
            api,
            span_sink,
        }
    }

    pub fn register_subscriptions(&self, registrar: &mut SubscriptionRegistrar) {
        registrar.subscribe::<OrderStockReservedIntegrationEvent, _>(
            "shipments.order-stock-reserved",
            "IdempotentOrderStockReservedIntegrationEventHandler",
            IdempotentInboxHandler::new(
                self.pool.clone(),
                MESSAGING_SQL,
                self.wakeup.clone(),
                "Shipments.OrderStockReservedIntegrationEventHandler",
                Arc::new(OrderStockReservedShipmentsConsumer {
                    api: Arc::clone(&self.api),
                }),
                self.span_sink.clone(),
            ),
        );
        registrar.subscribe::<OrderCancelledIntegrationEvent, _>(
            "shipments.order-cancelled",
            "IdempotentOrderCancelledIntegrationEventHandler",
            IdempotentInboxHandler::new(
                self.pool.clone(),
                MESSAGING_SQL,
                self.wakeup.clone(),
                "Shipments.OrderCancelledIntegrationEventHandler",
                Arc::new(OrderCancelledShipmentsConsumer {
                    api: Arc::clone(&self.api),
                }),
                self.span_sink.clone(),
            ),
        );
    }

    pub fn start_outbox(self, outbox_tracker: Arc<OutboxActivityTracker>) -> ShipmentsModuleRuntime {
        let dispatcher = Arc::new(ShipmentsOutboxDispatcher {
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
        ShipmentsModuleRuntime {
            api: self.api,
            schema_descriptor: RegisteredModuleSchema {
                module_name: "Shipments".into(),
                schema_name: "shipments".into(),
                db_context: "ShipmentsDbContext".into(),
            },
            outbox_handle,
        }
    }
}
