use async_trait::async_trait;
use chrono::{DateTime, Utc};
use orbit_common_domain::{AppError, OrbitResult};
use orbit_inventory_application::abstractions::PurchaseOrderRepository;
use orbit_inventory_domain::{InventoryErrors, PurchaseOrder, PurchaseReceipt};
use sqlx::{Postgres, Row, Transaction};
use uuid::Uuid;

use super::inventory_repository::{
    map_stock_item, write_movement_insert, write_stock_update, PgInventoryRepository,
};

fn database_error(error: sqlx::Error) -> AppError {
    AppError::failure("Inventory.DatabaseError", error.to_string())
}

async fn locked_order(tx: &mut Transaction<'_, Postgres>, id: Uuid) -> OrbitResult<PurchaseOrder> {
    let row = sqlx::query(r#"SELECT id, product_id, supplier, ordered_quantity, received_quantity, status, created_at_utc, updated_at_utc
        FROM inventory.purchase_orders WHERE id = $1 FOR UPDATE"#)
        .bind(id).fetch_optional(&mut **tx).await.map_err(database_error)?
        .ok_or_else(|| AppError::not_found("Inventory.PurchaseOrderNotFound","Purchase order was not found."))?;
    Ok(PurchaseOrder {
        id: row.get("id"),
        product_id: row.get("product_id"),
        supplier: row.get("supplier"),
        ordered_quantity: row.get("ordered_quantity"),
        received_quantity: row.get("received_quantity"),
        status: row.get("status"),
        created_at_utc: row.get("created_at_utc"),
        updated_at_utc: row.get("updated_at_utc"),
    })
}

async fn save_order(tx: &mut Transaction<'_, Postgres>, order: &PurchaseOrder) -> OrbitResult<()> {
    sqlx::query(
        r#"UPDATE inventory.purchase_orders
        SET received_quantity = $2, status = $3, updated_at_utc = $4 WHERE id = $1"#,
    )
    .bind(order.id)
    .bind(order.received_quantity)
    .bind(&order.status)
    .bind(order.updated_at_utc)
    .execute(&mut **tx)
    .await
    .map_err(database_error)?;
    Ok(())
}

#[async_trait]
impl PurchaseOrderRepository for PgInventoryRepository {
    async fn insert_order(&self, order: &PurchaseOrder) -> OrbitResult<()> {
        let mut tx = self.pool.begin().await.map_err(database_error)?;
        let discontinued: bool = sqlx::query_scalar(
            r#"SELECT is_discontinued FROM inventory.stock_items WHERE product_id = $1 FOR SHARE"#,
        )
        .bind(order.product_id)
        .fetch_optional(&mut *tx)
        .await
        .map_err(database_error)?
        .ok_or_else(|| InventoryErrors::stock_item_not_found(order.product_id))?;
        PurchaseOrder::ensure_active_stock(discontinued)?;
        sqlx::query(r#"INSERT INTO inventory.purchase_orders
            (id, product_id, supplier, ordered_quantity, received_quantity, status, created_at_utc, updated_at_utc)
            VALUES ($1,$2,$3,$4,$5,$6,$7,$8)"#)
            .bind(order.id).bind(order.product_id).bind(&order.supplier).bind(order.ordered_quantity)
            .bind(order.received_quantity).bind(&order.status).bind(order.created_at_utc).bind(order.updated_at_utc)
            .execute(&mut *tx).await.map_err(database_error)?;
        tx.commit().await.map_err(database_error)
    }

    async fn receive_order(
        &self,
        id: Uuid,
        receipt: &PurchaseReceipt,
        now: DateTime<Utc>,
    ) -> OrbitResult<()> {
        let mut tx = self.pool.begin().await.map_err(database_error)?;
        let mut order = locked_order(&mut tx, id).await?;
        let recorded: Option<i32> = sqlx::query_scalar(
            r#"SELECT quantity FROM inventory.purchase_order_receipts
            WHERE purchase_order_id = $1 AND receipt_reference = $2"#,
        )
        .bind(id)
        .bind(&receipt.reference)
        .fetch_optional(&mut *tx)
        .await
        .map_err(database_error)?;
        if let Some(quantity) = recorded {
            if quantity != receipt.quantity {
                return Err(AppError::conflict(
                    "Inventory.ReceiptReferenceConflict",
                    "This receipt reference was already used with a different quantity.",
                ));
            }
            return Ok(());
        }
        order.receive(receipt, now)?;
        let row = sqlx::query(
            r#"SELECT *, xmin::text AS xmin_token FROM inventory.stock_items
            WHERE product_id = $1 ORDER BY product_id FOR UPDATE"#,
        )
        .bind(order.product_id)
        .fetch_optional(&mut *tx)
        .await
        .map_err(database_error)?
        .ok_or_else(|| InventoryErrors::stock_item_not_found(order.product_id))?;
        let mut stock = map_stock_item(&row);
        PurchaseOrder::ensure_active_stock(stock.is_discontinued)?;
        let movement = stock.restock(receipt.quantity, &receipt.reference, now)?;
        write_stock_update(&mut tx, &stock).await?;
        write_movement_insert(&mut tx, &movement).await?;
        sqlx::query(
            r#"INSERT INTO inventory.purchase_order_receipts
            (purchase_order_id, receipt_reference, quantity) VALUES ($1,$2,$3)"#,
        )
        .bind(id)
        .bind(&receipt.reference)
        .bind(receipt.quantity)
        .execute(&mut *tx)
        .await
        .map_err(database_error)?;
        save_order(&mut tx, &order).await?;
        tx.commit().await.map_err(database_error)
    }

    async fn cancel_order(&self, id: Uuid, now: DateTime<Utc>) -> OrbitResult<()> {
        let mut tx = self.pool.begin().await.map_err(database_error)?;
        let mut order = locked_order(&mut tx, id).await?;
        if order.status != "Cancelled" {
            order.cancel(now)?;
            save_order(&mut tx, &order).await?;
        }
        tx.commit().await.map_err(database_error)
    }
}
