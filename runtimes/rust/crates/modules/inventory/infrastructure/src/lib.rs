use std::collections::HashMap;
use std::sync::atomic::Ordering;
use std::sync::Arc;

use async_trait::async_trait;
use chrono::{DateTime, Utc};
use orbit_catalog_integration_events::{
    ProductDiscontinuedIntegrationEvent, ProductPublishedIntegrationEvent,
};
use orbit_common_application::{DateTimeProvider, EventBus, SpanSink};
use orbit_common_domain::{AppError, DomainEventEnvelope, OrbitResult};
use orbit_common_event_bus::{SubscriptionRegistrar, TypedIntegrationEventHandler};
use orbit_common_infrastructure::{
    define_module_messaging_sql, insert_outbox_events_in_tx, spawn_module_outbox_processor,
    try_active_module_tx, IdempotentInboxHandler, ModuleMessagingSql, ModuleOutboxDispatcher,
    OutboxActivityTracker, OutboxWakeupSignal, RegisteredModuleSchema,
};
use orbit_inventory_application::{
    InventoryModuleApi, InventoryReadRepository, InventoryRepository, StockItemResponse,
    StockMovementResponse,
};
use orbit_inventory_domain::{
    LowStockDetectedDomainEvent, OrderStockRejectedDomainEvent, OrderStockReservedDomainEvent,
    ReservationStatus, StockItem, StockMovement, StockReservation, StockReservationLine,
};
use orbit_orders_integration_events::{OrderCancelledIntegrationEvent, OrderPlacedIntegrationEvent};
use orbit_shipments_integration_events::ShipmentDispatchedIntegrationEvent;
use sqlx::{PgPool, Postgres, Row, Transaction};
use tokio::task::JoinHandle;
use uuid::Uuid;

const MESSAGING_SQL: ModuleMessagingSql =
    define_module_messaging_sql!("inventory", "InventoryDbContext");

const MIGRATION_STATEMENTS: &[&str] = &[
    "CREATE SCHEMA IF NOT EXISTS inventory",
    r#"CREATE TABLE IF NOT EXISTS inventory.schema_migrations (
        version varchar(150) PRIMARY KEY,
        applied_at_utc timestamptz NOT NULL DEFAULT now()
    )"#,
    r#"CREATE TABLE IF NOT EXISTS inventory.outbox_messages (
        id uuid PRIMARY KEY,
        type varchar(300) NOT NULL,
        content jsonb NOT NULL,
        trace_parent varchar(128) NULL,
        occurred_on_utc timestamptz NOT NULL,
        processed_on_utc timestamptz NULL,
        error varchar(2000) NULL
    )"#,
    r#"CREATE INDEX IF NOT EXISTS ix_outbox_messages_processed_on_utc_occurred_on_utc
        ON inventory.outbox_messages (processed_on_utc, occurred_on_utc)"#,
    r#"CREATE TABLE IF NOT EXISTS inventory.outbox_message_consumers (
        outbox_message_id uuid NOT NULL,
        name varchar(500) NOT NULL,
        PRIMARY KEY (outbox_message_id, name)
    )"#,
    r#"CREATE TABLE IF NOT EXISTS inventory.inbox_messages (
        id uuid PRIMARY KEY,
        type varchar(300) NOT NULL,
        content jsonb NOT NULL,
        occurred_on_utc timestamptz NOT NULL,
        processed_on_utc timestamptz NOT NULL
    )"#,
    r#"CREATE TABLE IF NOT EXISTS inventory.inbox_message_consumers (
        inbox_message_id uuid NOT NULL,
        name varchar(500) NOT NULL,
        PRIMARY KEY (inbox_message_id, name)
    )"#,
    r#"CREATE TABLE IF NOT EXISTS inventory.stock_items (
        id uuid PRIMARY KEY,
        product_id uuid NOT NULL,
        sku varchar(40) NOT NULL,
        product_name varchar(200) NOT NULL,
        quantity_on_hand integer NOT NULL,
        quantity_reserved integer NOT NULL,
        reorder_threshold integer NOT NULL,
        is_discontinued boolean NOT NULL,
        updated_at_utc timestamptz NOT NULL
    )"#,
    "CREATE UNIQUE INDEX IF NOT EXISTS ix_stock_items_product_id ON inventory.stock_items (product_id)",
    "CREATE UNIQUE INDEX IF NOT EXISTS ix_stock_items_sku ON inventory.stock_items (sku)",
    r#"CREATE TABLE IF NOT EXISTS inventory.stock_movements (
        id uuid PRIMARY KEY,
        stock_item_id uuid NOT NULL,
        product_id uuid NOT NULL,
        sku varchar(40) NOT NULL,
        movement_type varchar(30) NOT NULL,
        quantity_delta integer NOT NULL,
        reference varchar(250) NOT NULL,
        occurred_at_utc timestamptz NOT NULL
    )"#,
    r#"CREATE INDEX IF NOT EXISTS ix_stock_movements_product_id_occurred_at_utc
        ON inventory.stock_movements (product_id, occurred_at_utc)"#,
    r#"CREATE TABLE IF NOT EXISTS inventory.stock_reservations (
        id uuid PRIMARY KEY,
        order_id uuid NOT NULL,
        order_number varchar(40) NOT NULL,
        recipient_name varchar(200) NOT NULL,
        shipping_street varchar(250) NOT NULL,
        shipping_city varchar(100) NOT NULL,
        shipping_country varchar(100) NOT NULL,
        shipping_postal_code varchar(30) NOT NULL,
        status varchar(30) NOT NULL,
        rejection_reason varchar(1000) NULL,
        created_at_utc timestamptz NOT NULL,
        updated_at_utc timestamptz NOT NULL
    )"#,
    "CREATE UNIQUE INDEX IF NOT EXISTS ix_stock_reservations_order_id ON inventory.stock_reservations (order_id)",
    r#"CREATE TABLE IF NOT EXISTS inventory.stock_reservation_lines (
        id uuid PRIMARY KEY,
        stock_reservation_id uuid NOT NULL REFERENCES inventory.stock_reservations(id) ON DELETE CASCADE,
        product_id uuid NOT NULL,
        sku varchar(40) NOT NULL,
        product_name varchar(200) NOT NULL,
        quantity integer NOT NULL
    )"#,
    r#"CREATE INDEX IF NOT EXISTS ix_stock_reservation_lines_stock_reservation_id
        ON inventory.stock_reservation_lines (stock_reservation_id)"#,
];

pub async fn migrate_inventory_schema(pool: &PgPool) -> Result<(), String> {
    for stmt in MIGRATION_STATEMENTS {
        sqlx::query(stmt)
            .execute(pool)
            .await
            .map_err(|e| format!("Inventory DDL failed: {e}"))?;
    }
    sqlx::query(
        "INSERT INTO inventory.schema_migrations (version) VALUES ('20261202105254_InitialCreate') ON CONFLICT (version) DO NOTHING",
    )
    .execute(pool)
    .await
    .map_err(|e| format!("Inventory schema_migrations insert failed: {e}"))?;
    Ok(())
}

struct PgInventoryRepository {
    pool: PgPool,
    wakeup: OutboxWakeupSignal,
}

#[async_trait]
impl InventoryRepository for PgInventoryRepository {
    async fn get_by_product_id(&self, product_id: Uuid) -> OrbitResult<Option<StockItem>> {
        let sql = r#"SELECT id, product_id, sku, product_name, quantity_on_hand, quantity_reserved,
                            reorder_threshold, is_discontinued, updated_at_utc
                     FROM inventory.stock_items
                     WHERE product_id = $1"#;

        let row_opt = if let Some(shared) = try_active_module_tx("inventory") {
            let mut guard = shared.tx.lock().await;
            let tx = guard
                .as_mut()
                .ok_or_else(|| AppError::failure("Inventory.TxClosed", "Active tx missing"))?;
            sqlx::query(sql)
                .bind(product_id)
                .fetch_optional(&mut **tx)
                .await
                .map_err(|e| AppError::failure("Inventory.DbError", e.to_string()))?
        } else {
            sqlx::query(sql)
                .bind(product_id)
                .fetch_optional(&self.pool)
                .await
                .map_err(|e| AppError::failure("Inventory.DbError", e.to_string()))?
        };

        Ok(row_opt.map(|r| map_stock_item(&r)))
    }

    async fn get_by_product_ids_for_update(
        &self,
        ordered_product_ids: &[Uuid],
    ) -> OrbitResult<HashMap<Uuid, StockItem>> {
        if ordered_product_ids.is_empty() {
            return Ok(HashMap::new());
        }
        let mut sorted = ordered_product_ids.to_vec();
        sorted.sort();

        // Deadlock-free ordered FOR UPDATE row lock with xmin system column
        let sql = r#"SELECT *, xmin::text AS xmin_token
                     FROM inventory.stock_items
                     WHERE product_id = ANY($1)
                     ORDER BY product_id
                     FOR UPDATE"#;

        let rows = if let Some(shared) = try_active_module_tx("inventory") {
            let mut guard = shared.tx.lock().await;
            let tx = guard
                .as_mut()
                .ok_or_else(|| AppError::failure("Inventory.TxClosed", "Active tx missing"))?;
            sqlx::query(sql)
                .bind(&sorted)
                .fetch_all(&mut **tx)
                .await
                .map_err(|e| AppError::failure("Inventory.ForUpdateError", e.to_string()))?
        } else {
            sqlx::query(sql)
                .bind(&sorted)
                .fetch_all(&self.pool)
                .await
                .map_err(|e| AppError::failure("Inventory.ForUpdateError", e.to_string()))?
        };

        let mut map = HashMap::with_capacity(rows.len());
        for r in rows {
            let item = map_stock_item(&r);
            map.insert(item.product_id, item);
        }
        Ok(map)
    }

    async fn get_reservation_by_order_id(
        &self,
        order_id: Uuid,
    ) -> OrbitResult<Option<StockReservation>> {
        let head_sql = r#"SELECT id, order_id, order_number, recipient_name, shipping_street,
                                 shipping_city, shipping_country, shipping_postal_code,
                                 status, rejection_reason, created_at_utc, updated_at_utc
                          FROM inventory.stock_reservations
                          WHERE order_id = $1"#;
        let lines_sql = r#"SELECT id, stock_reservation_id, product_id, sku, product_name, quantity
                           FROM inventory.stock_reservation_lines
                           WHERE stock_reservation_id = $1"#;

        if let Some(shared) = try_active_module_tx("inventory") {
            let mut guard = shared.tx.lock().await;
            let tx = guard
                .as_mut()
                .ok_or_else(|| AppError::failure("Inventory.TxClosed", "Active tx missing"))?;
            let Some(head) = sqlx::query(head_sql)
                .bind(order_id)
                .fetch_optional(&mut **tx)
                .await
                .map_err(|e| AppError::failure("Inventory.DbError", e.to_string()))?
            else {
                return Ok(None);
            };
            let res_id: Uuid = head.get("id");
            let line_rows = sqlx::query(lines_sql)
                .bind(res_id)
                .fetch_all(&mut **tx)
                .await
                .map_err(|e| AppError::failure("Inventory.DbError", e.to_string()))?;
            return Ok(Some(map_reservation(&head, line_rows)));
        }

        let Some(head) = sqlx::query(head_sql)
            .bind(order_id)
            .fetch_optional(&self.pool)
            .await
            .map_err(|e| AppError::failure("Inventory.DbError", e.to_string()))?
        else {
            return Ok(None);
        };
        let res_id: Uuid = head.get("id");
        let line_rows = sqlx::query(lines_sql)
            .bind(res_id)
            .fetch_all(&self.pool)
            .await
            .map_err(|e| AppError::failure("Inventory.DbError", e.to_string()))?;
        Ok(Some(map_reservation(&head, line_rows)))
    }

    async fn insert_provisioned_stock(
        &self,
        item: &StockItem,
        initial_movement: Option<&StockMovement>,
    ) -> OrbitResult<()> {
        if let Some(shared) = try_active_module_tx("inventory") {
            let mut guard = shared.tx.lock().await;
            let tx = guard
                .as_mut()
                .ok_or_else(|| AppError::failure("Inventory.TxClosed", "Active tx missing"))?;
            write_provision_stock(tx, item, initial_movement).await?;
            return Ok(());
        }

        let mut tx = self
            .pool
            .begin()
            .await
            .map_err(|e| AppError::failure("Inventory.BeginTx", e.to_string()))?;
        write_provision_stock(&mut tx, item, initial_movement).await?;
        tx.commit()
            .await
            .map_err(|e| AppError::failure("Inventory.CommitTx", e.to_string()))?;
        Ok(())
    }

    async fn update_stock_with_movement(
        &self,
        item: &StockItem,
        movement: Option<&StockMovement>,
        events: &[DomainEventEnvelope],
    ) -> OrbitResult<()> {
        if let Some(shared) = try_active_module_tx("inventory") {
            let mut guard = shared.tx.lock().await;
            let tx = guard
                .as_mut()
                .ok_or_else(|| AppError::failure("Inventory.TxClosed", "Active tx missing"))?;
            write_stock_update(tx, item).await?;
            if let Some(m) = movement {
                write_movement_insert(tx, m).await?;
            }
            if insert_outbox_events_in_tx(tx, &MESSAGING_SQL, events).await? {
                shared.wrote_outbox.store(true, Ordering::SeqCst);
            }
            return Ok(());
        }

        let mut tx = self
            .pool
            .begin()
            .await
            .map_err(|e| AppError::failure("Inventory.BeginTx", e.to_string()))?;
        write_stock_update(&mut tx, item).await?;
        if let Some(m) = movement {
            write_movement_insert(&mut tx, m).await?;
        }
        let wrote = insert_outbox_events_in_tx(&mut tx, &MESSAGING_SQL, events).await?;
        tx.commit()
            .await
            .map_err(|e| AppError::failure("Inventory.CommitTx", e.to_string()))?;
        if wrote {
            self.wakeup.pulse();
        }
        Ok(())
    }

    async fn save_new_reservation_atomic(
        &self,
        updated_items: &[StockItem],
        movements: &[StockMovement],
        reservation: &StockReservation,
        events: &[DomainEventEnvelope],
    ) -> OrbitResult<()> {
        if let Some(shared) = try_active_module_tx("inventory") {
            let mut guard = shared.tx.lock().await;
            let tx = guard
                .as_mut()
                .ok_or_else(|| AppError::failure("Inventory.TxClosed", "Active tx missing"))?;
            for item in updated_items {
                write_stock_update(tx, item).await?;
            }
            for mov in movements {
                write_movement_insert(tx, mov).await?;
            }
            write_reservation_insert(tx, reservation).await?;
            if insert_outbox_events_in_tx(tx, &MESSAGING_SQL, events).await? {
                shared.wrote_outbox.store(true, Ordering::SeqCst);
            }
            return Ok(());
        }

        let mut tx = self
            .pool
            .begin()
            .await
            .map_err(|e| AppError::failure("Inventory.BeginTx", e.to_string()))?;
        for item in updated_items {
            write_stock_update(&mut tx, item).await?;
        }
        for mov in movements {
            write_movement_insert(&mut tx, mov).await?;
        }
        write_reservation_insert(&mut tx, reservation).await?;
        let wrote = insert_outbox_events_in_tx(&mut tx, &MESSAGING_SQL, events).await?;
        tx.commit()
            .await
            .map_err(|e| AppError::failure("Inventory.CommitTx", e.to_string()))?;
        if wrote {
            self.wakeup.pulse();
        }
        Ok(())
    }

    async fn update_existing_reservation_atomic(
        &self,
        updated_items: &[StockItem],
        movements: &[StockMovement],
        reservation: &StockReservation,
        events: &[DomainEventEnvelope],
    ) -> OrbitResult<()> {
        if let Some(shared) = try_active_module_tx("inventory") {
            let mut guard = shared.tx.lock().await;
            let tx = guard
                .as_mut()
                .ok_or_else(|| AppError::failure("Inventory.TxClosed", "Active tx missing"))?;
            for item in updated_items {
                write_stock_update(tx, item).await?;
            }
            for mov in movements {
                write_movement_insert(tx, mov).await?;
            }
            write_reservation_status_update(tx, reservation).await?;
            if insert_outbox_events_in_tx(tx, &MESSAGING_SQL, events).await? {
                shared.wrote_outbox.store(true, Ordering::SeqCst);
            }
            return Ok(());
        }

        let mut tx = self
            .pool
            .begin()
            .await
            .map_err(|e| AppError::failure("Inventory.BeginTx", e.to_string()))?;
        for item in updated_items {
            write_stock_update(&mut tx, item).await?;
        }
        for mov in movements {
            write_movement_insert(&mut tx, mov).await?;
        }
        write_reservation_status_update(&mut tx, reservation).await?;
        let wrote = insert_outbox_events_in_tx(&mut tx, &MESSAGING_SQL, events).await?;
        tx.commit()
            .await
            .map_err(|e| AppError::failure("Inventory.CommitTx", e.to_string()))?;
        if wrote {
            self.wakeup.pulse();
        }
        Ok(())
    }
}

fn map_stock_item(r: &sqlx::postgres::PgRow) -> StockItem {
    StockItem::rehydrate(
        r.get("id"),
        r.get("product_id"),
        r.get("sku"),
        r.get("product_name"),
        r.get("quantity_on_hand"),
        r.get("quantity_reserved"),
        r.get("reorder_threshold"),
        r.get("is_discontinued"),
        r.get("updated_at_utc"),
    )
}

fn map_reservation(
    head: &sqlx::postgres::PgRow,
    line_rows: Vec<sqlx::postgres::PgRow>,
) -> StockReservation {
    let status_raw: String = head.get("status");
    let lines = line_rows
        .into_iter()
        .map(|lr| StockReservationLine {
            id: lr.get("id"),
            stock_reservation_id: lr.get("stock_reservation_id"),
            product_id: lr.get("product_id"),
            sku: lr.get("sku"),
            product_name: lr.get("product_name"),
            quantity: lr.get("quantity"),
        })
        .collect();
    StockReservation::rehydrate(
        head.get("id"),
        head.get("order_id"),
        head.get("order_number"),
        head.get("recipient_name"),
        head.get("shipping_street"),
        head.get("shipping_city"),
        head.get("shipping_country"),
        head.get("shipping_postal_code"),
        ReservationStatus::parse(&status_raw),
        head.get("rejection_reason"),
        head.get("created_at_utc"),
        head.get("updated_at_utc"),
        lines,
    )
}

async fn write_provision_stock(
    tx: &mut Transaction<'_, Postgres>,
    item: &StockItem,
    initial_movement: Option<&StockMovement>,
) -> OrbitResult<()> {
    let inserted = sqlx::query(
        r#"INSERT INTO inventory.stock_items (
            id, product_id, sku, product_name, quantity_on_hand, quantity_reserved,
            reorder_threshold, is_discontinued, updated_at_utc
        ) VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9)
        ON CONFLICT (product_id) DO NOTHING"#,
    )
    .bind(item.id)
    .bind(item.product_id)
    .bind(&item.sku)
    .bind(&item.product_name)
    .bind(item.quantity_on_hand)
    .bind(item.quantity_reserved)
    .bind(item.reorder_threshold)
    .bind(item.is_discontinued)
    .bind(item.updated_at_utc)
    .execute(&mut **tx)
    .await
    .map_err(|e| AppError::failure("Inventory.ProvisionFailed", e.to_string()))?;

    if inserted.rows_affected() > 0 {
        if let Some(m) = initial_movement {
            write_movement_insert(tx, m).await?;
        }
    }
    Ok(())
}

async fn write_stock_update(tx: &mut Transaction<'_, Postgres>, item: &StockItem) -> OrbitResult<()> {
    sqlx::query(
        r#"UPDATE inventory.stock_items
           SET quantity_on_hand = $2,
               quantity_reserved = $3,
               reorder_threshold = $4,
               is_discontinued = $5,
               updated_at_utc = $6
           WHERE id = $1"#,
    )
    .bind(item.id)
    .bind(item.quantity_on_hand)
    .bind(item.quantity_reserved)
    .bind(item.reorder_threshold)
    .bind(item.is_discontinued)
    .bind(item.updated_at_utc)
    .execute(&mut **tx)
    .await
    .map_err(|e| AppError::failure("Inventory.StockUpdateFailed", e.to_string()))?;
    Ok(())
}

async fn write_movement_insert(
    tx: &mut Transaction<'_, Postgres>,
    mov: &StockMovement,
) -> OrbitResult<()> {
    sqlx::query(
        r#"INSERT INTO inventory.stock_movements (
            id, stock_item_id, product_id, sku, movement_type, quantity_delta, reference, occurred_at_utc
        ) VALUES ($1, $2, $3, $4, $5, $6, $7, $8)"#,
    )
    .bind(mov.id)
    .bind(mov.stock_item_id)
    .bind(mov.product_id)
    .bind(&mov.sku)
    .bind(mov.movement_type.as_str())
    .bind(mov.quantity_delta)
    .bind(&mov.reference)
    .bind(mov.occurred_at_utc)
    .execute(&mut **tx)
    .await
    .map_err(|e| AppError::failure("Inventory.MovementInsertFailed", e.to_string()))?;
    Ok(())
}

async fn write_reservation_insert(
    tx: &mut Transaction<'_, Postgres>,
    reservation: &StockReservation,
) -> OrbitResult<()> {
    sqlx::query(
        r#"INSERT INTO inventory.stock_reservations (
            id, order_id, order_number, recipient_name, shipping_street, shipping_city,
            shipping_country, shipping_postal_code, status, rejection_reason,
            created_at_utc, updated_at_utc
        ) VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $11, $12)"#,
    )
    .bind(reservation.id)
    .bind(reservation.order_id)
    .bind(&reservation.order_number)
    .bind(&reservation.recipient_name)
    .bind(&reservation.shipping_street)
    .bind(&reservation.shipping_city)
    .bind(&reservation.shipping_country)
    .bind(&reservation.shipping_postal_code)
    .bind(reservation.status.as_str())
    .bind(&reservation.rejection_reason)
    .bind(reservation.created_at_utc)
    .bind(reservation.updated_at_utc)
    .execute(&mut **tx)
    .await
    .map_err(|e| AppError::failure("Inventory.ReservationInsertFailed", e.to_string()))?;

    for line in &reservation.lines {
        sqlx::query(
            r#"INSERT INTO inventory.stock_reservation_lines (
                id, stock_reservation_id, product_id, sku, product_name, quantity
            ) VALUES ($1, $2, $3, $4, $5, $6)"#,
        )
        .bind(line.id)
        .bind(line.stock_reservation_id)
        .bind(line.product_id)
        .bind(&line.sku)
        .bind(&line.product_name)
        .bind(line.quantity)
        .execute(&mut **tx)
        .await
        .map_err(|e| AppError::failure("Inventory.ReservationLineInsertFailed", e.to_string()))?;
    }
    Ok(())
}

async fn write_reservation_status_update(
    tx: &mut Transaction<'_, Postgres>,
    reservation: &StockReservation,
) -> OrbitResult<()> {
    sqlx::query(
        r#"UPDATE inventory.stock_reservations
           SET status = $2, updated_at_utc = $3
           WHERE id = $1"#,
    )
    .bind(reservation.id)
    .bind(reservation.status.as_str())
    .bind(reservation.updated_at_utc)
    .execute(&mut **tx)
    .await
    .map_err(|e| AppError::failure("Inventory.ReservationUpdateFailed", e.to_string()))?;
    Ok(())
}

struct PgInventoryReadRepository {
    pool: PgPool,
}

#[async_trait]
impl InventoryReadRepository for PgInventoryReadRepository {
    async fn get_stock_items(&self, low_stock_only: bool) -> OrbitResult<Vec<StockItemResponse>> {
        let rows = sqlx::query(
            r#"SELECT
                s.id,
                s.product_id,
                s.sku,
                s.product_name,
                s.quantity_on_hand,
                s.quantity_reserved,
                (s.quantity_on_hand - s.quantity_reserved) AS available_quantity,
                s.reorder_threshold,
                ((s.quantity_on_hand - s.quantity_reserved) <= s.reorder_threshold AND NOT s.is_discontinued) AS is_low_stock,
                s.is_discontinued,
                s.updated_at_utc
            FROM inventory.stock_items s
            WHERE (NOT $1 OR ((s.quantity_on_hand - s.quantity_reserved) <= s.reorder_threshold AND NOT s.is_discontinued))
            ORDER BY s.sku ASC"#,
        )
        .bind(low_stock_only)
        .fetch_all(&self.pool)
        .await
        .map_err(|e| AppError::failure("Inventory.QueryError", e.to_string()))?;

        Ok(rows.iter().map(map_stock_response).collect())
    }

    async fn get_stock_by_product(
        &self,
        product_id: Uuid,
    ) -> OrbitResult<Option<StockItemResponse>> {
        let row_opt = sqlx::query(
            r#"SELECT
                s.id,
                s.product_id,
                s.sku,
                s.product_name,
                s.quantity_on_hand,
                s.quantity_reserved,
                (s.quantity_on_hand - s.quantity_reserved) AS available_quantity,
                s.reorder_threshold,
                ((s.quantity_on_hand - s.quantity_reserved) <= s.reorder_threshold AND NOT s.is_discontinued) AS is_low_stock,
                s.is_discontinued,
                s.updated_at_utc
            FROM inventory.stock_items s
            WHERE s.product_id = $1"#,
        )
        .bind(product_id)
        .fetch_optional(&self.pool)
        .await
        .map_err(|e| AppError::failure("Inventory.QueryError", e.to_string()))?;

        Ok(row_opt.map(|r| map_stock_response(&r)))
    }

    async fn get_stock_movements(
        &self,
        product_id: Option<Uuid>,
        limit: i32,
    ) -> OrbitResult<Vec<StockMovementResponse>> {
        let rows = sqlx::query(
            r#"SELECT
                m.id,
                m.product_id,
                m.sku,
                m.movement_type,
                m.quantity_delta,
                m.reference,
                m.occurred_at_utc
            FROM inventory.stock_movements m
            WHERE ($1::uuid IS NULL OR m.product_id = $1)
            ORDER BY m.occurred_at_utc DESC
            LIMIT $2"#,
        )
        .bind(product_id)
        .bind(limit as i64)
        .fetch_all(&self.pool)
        .await
        .map_err(|e| AppError::failure("Inventory.QueryError", e.to_string()))?;

        Ok(rows
            .into_iter()
            .map(|r| StockMovementResponse {
                id: r.get("id"),
                product_id: r.get("product_id"),
                sku: r.get("sku"),
                movement_type: r.get("movement_type"),
                quantity_delta: r.get("quantity_delta"),
                reference: r.get("reference"),
                occurred_at_utc: r.get("occurred_at_utc"),
            })
            .collect())
    }
}

fn map_stock_response(r: &sqlx::postgres::PgRow) -> StockItemResponse {
    StockItemResponse {
        id: r.get("id"),
        product_id: r.get("product_id"),
        sku: r.get("sku"),
        product_name: r.get("product_name"),
        quantity_on_hand: r.get("quantity_on_hand"),
        quantity_reserved: r.get("quantity_reserved"),
        available_quantity: r.get("available_quantity"),
        reorder_threshold: r.get("reorder_threshold"),
        is_low_stock: r.get("is_low_stock"),
        is_discontinued: r.get("is_discontinued"),
        updated_at_utc: r.get("updated_at_utc"),
    }
}

struct InventoryOutboxDispatcher {
    api: Arc<InventoryModuleApi>,
}

#[async_trait]
impl ModuleOutboxDispatcher for InventoryOutboxDispatcher {
    fn handlers_for(&self, event_type: &str) -> Vec<&'static str> {
        match event_type {
            OrderStockReservedDomainEvent::EVENT_TYPE => {
                vec!["OrderStockReservedDomainEventHandler"]
            }
            OrderStockRejectedDomainEvent::EVENT_TYPE => {
                vec!["OrderStockRejectedDomainEventHandler"]
            }
            LowStockDetectedDomainEvent::EVENT_TYPE => {
                vec!["LowStockDetectedDomainEventHandler"]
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
            "OrderStockReservedDomainEventHandler" => {
                let ev: OrderStockReservedDomainEvent = serde_json::from_value(content.clone())
                    .map_err(|e| AppError::failure("Outbox.Deserialize", e.to_string()))?;
                self.api
                    .on_order_stock_reserved_domain_event(event_id, occurred_on_utc, ev)
                    .await
            }
            "OrderStockRejectedDomainEventHandler" => {
                let ev: OrderStockRejectedDomainEvent = serde_json::from_value(content.clone())
                    .map_err(|e| AppError::failure("Outbox.Deserialize", e.to_string()))?;
                self.api
                    .on_order_stock_rejected_domain_event(event_id, occurred_on_utc, ev)
                    .await
            }
            "LowStockDetectedDomainEventHandler" => {
                let ev: LowStockDetectedDomainEvent = serde_json::from_value(content.clone())
                    .map_err(|e| AppError::failure("Outbox.Deserialize", e.to_string()))?;
                self.api
                    .on_low_stock_detected_domain_event(event_id, occurred_on_utc, ev)
                    .await
            }
            _ => Ok(()),
        }
    }
}

struct ProductPublishedConsumer {
    api: Arc<InventoryModuleApi>,
}

#[async_trait]
impl TypedIntegrationEventHandler<ProductPublishedIntegrationEvent> for ProductPublishedConsumer {
    async fn handle(&self, event: ProductPublishedIntegrationEvent) -> Result<(), String> {
        self.api
            .handle_product_published(event)
            .await
            .map_err(|e| e.to_string())
    }
}

struct ProductDiscontinuedConsumer {
    api: Arc<InventoryModuleApi>,
}

#[async_trait]
impl TypedIntegrationEventHandler<ProductDiscontinuedIntegrationEvent>
    for ProductDiscontinuedConsumer
{
    async fn handle(&self, event: ProductDiscontinuedIntegrationEvent) -> Result<(), String> {
        self.api
            .handle_product_discontinued(event)
            .await
            .map_err(|e| e.to_string())
    }
}

struct OrderPlacedConsumer {
    api: Arc<InventoryModuleApi>,
}

#[async_trait]
impl TypedIntegrationEventHandler<OrderPlacedIntegrationEvent> for OrderPlacedConsumer {
    async fn handle(&self, event: OrderPlacedIntegrationEvent) -> Result<(), String> {
        self.api
            .handle_order_placed(event)
            .await
            .map_err(|e| e.to_string())
    }
}

struct OrderCancelledConsumer {
    api: Arc<InventoryModuleApi>,
}

#[async_trait]
impl TypedIntegrationEventHandler<OrderCancelledIntegrationEvent> for OrderCancelledConsumer {
    async fn handle(&self, event: OrderCancelledIntegrationEvent) -> Result<(), String> {
        self.api
            .handle_order_cancelled(event)
            .await
            .map_err(|e| e.to_string())
    }
}

struct ShipmentDispatchedConsumer {
    api: Arc<InventoryModuleApi>,
}

#[async_trait]
impl TypedIntegrationEventHandler<ShipmentDispatchedIntegrationEvent>
    for ShipmentDispatchedConsumer
{
    async fn handle(&self, event: ShipmentDispatchedIntegrationEvent) -> Result<(), String> {
        self.api
            .handle_shipment_dispatched(event)
            .await
            .map_err(|e| e.to_string())
    }
}

pub struct InventoryModuleRuntime {
    pub api: Arc<InventoryModuleApi>,
    pub schema_descriptor: RegisteredModuleSchema,
    pub outbox_handle: JoinHandle<()>,
}

pub struct InventoryModuleBuilder {
    pool: PgPool,
    wakeup: OutboxWakeupSignal,
    pub api: Arc<InventoryModuleApi>,
    span_sink: Option<Arc<dyn SpanSink>>,
}

impl InventoryModuleBuilder {
    pub fn new(
        pool: PgPool,
        clock: Arc<dyn DateTimeProvider>,
        event_bus: Arc<dyn EventBus>,
        span_sink: Option<Arc<dyn SpanSink>>,
    ) -> Self {
        let wakeup = OutboxWakeupSignal::new();
        let repo = Arc::new(PgInventoryRepository {
            pool: pool.clone(),
            wakeup: wakeup.clone(),
        });
        let read_repo = Arc::new(PgInventoryReadRepository { pool: pool.clone() });
        let api = Arc::new(InventoryModuleApi::new(repo, read_repo, clock, event_bus));
        Self {
            pool,
            wakeup,
            api,
            span_sink,
        }
    }

    pub fn register_subscriptions(&self, registrar: &mut SubscriptionRegistrar) {
        registrar.subscribe::<ProductPublishedIntegrationEvent, _>(
            "inventory.product-published",
            "IdempotentProductPublishedIntegrationEventHandler",
            IdempotentInboxHandler::new(
                self.pool.clone(),
                MESSAGING_SQL,
                self.wakeup.clone(),
                "Inventory.ProductPublishedIntegrationEventHandler",
                Arc::new(ProductPublishedConsumer {
                    api: Arc::clone(&self.api),
                }),
                self.span_sink.clone(),
            ),
        );
        registrar.subscribe::<ProductDiscontinuedIntegrationEvent, _>(
            "inventory.product-discontinued",
            "IdempotentProductDiscontinuedIntegrationEventHandler",
            IdempotentInboxHandler::new(
                self.pool.clone(),
                MESSAGING_SQL,
                self.wakeup.clone(),
                "Inventory.ProductDiscontinuedIntegrationEventHandler",
                Arc::new(ProductDiscontinuedConsumer {
                    api: Arc::clone(&self.api),
                }),
                self.span_sink.clone(),
            ),
        );
        registrar.subscribe::<OrderPlacedIntegrationEvent, _>(
            "inventory.order-placed",
            "IdempotentOrderPlacedIntegrationEventHandler",
            IdempotentInboxHandler::new(
                self.pool.clone(),
                MESSAGING_SQL,
                self.wakeup.clone(),
                "Inventory.OrderPlacedIntegrationEventHandler",
                Arc::new(OrderPlacedConsumer {
                    api: Arc::clone(&self.api),
                }),
                self.span_sink.clone(),
            ),
        );
        registrar.subscribe::<OrderCancelledIntegrationEvent, _>(
            "inventory.order-cancelled",
            "IdempotentOrderCancelledIntegrationEventHandler",
            IdempotentInboxHandler::new(
                self.pool.clone(),
                MESSAGING_SQL,
                self.wakeup.clone(),
                "Inventory.OrderCancelledIntegrationEventHandler",
                Arc::new(OrderCancelledConsumer {
                    api: Arc::clone(&self.api),
                }),
                self.span_sink.clone(),
            ),
        );
        registrar.subscribe::<ShipmentDispatchedIntegrationEvent, _>(
            "inventory.shipment-dispatched",
            "IdempotentShipmentDispatchedIntegrationEventHandler",
            IdempotentInboxHandler::new(
                self.pool.clone(),
                MESSAGING_SQL,
                self.wakeup.clone(),
                "Inventory.ShipmentDispatchedIntegrationEventHandler",
                Arc::new(ShipmentDispatchedConsumer {
                    api: Arc::clone(&self.api),
                }),
                self.span_sink.clone(),
            ),
        );
    }

    pub fn start_outbox(self, outbox_tracker: Arc<OutboxActivityTracker>) -> InventoryModuleRuntime {
        let dispatcher = Arc::new(InventoryOutboxDispatcher {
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
        InventoryModuleRuntime {
            api: self.api,
            schema_descriptor: RegisteredModuleSchema {
                module_name: "Inventory".into(),
                schema_name: "inventory".into(),
                db_context: "InventoryDbContext".into(),
            },
            outbox_handle,
        }
    }
}
