mod inventory_db;
mod migrations;
mod purchase_orders;

pub use inventory_db::InventoryDb;
pub use migrations::migrate_inventory_schema;
pub(crate) use migrations::MESSAGING_SQL;

use modular_monolith_common_infrastructure::try_active_module_tx;
use uuid::Uuid;

/// Serializes the inbox handlers of one order inside the active inbox transaction, and
/// records (`record_cancellation = true`) or checks whether that order was cancelled.
/// A late `order-stock-reserved` event must never reserve stock for a cancelled order.
pub(crate) async fn lock_order_and_track_cancellation(
    order_id: Uuid,
    record_cancellation: bool,
) -> Result<bool, String> {
    let shared = try_active_module_tx("inventory").ok_or("Missing inbox transaction")?;
    let mut guard = shared.tx.lock().await;
    let tx = guard.as_mut().ok_or("Closed inbox transaction")?;
    sqlx::query("SELECT pg_advisory_xact_lock(hashtextextended($1::uuid::text, 0))")
        .bind(order_id)
        .execute(&mut **tx)
        .await
        .map_err(|e| e.to_string())?;
    if record_cancellation {
        sqlx::query(
            "INSERT INTO inventory.cancelled_orders (order_id) VALUES ($1) ON CONFLICT DO NOTHING",
        )
        .bind(order_id)
        .execute(&mut **tx)
        .await
        .map_err(|e| e.to_string())?;
        return Ok(true);
    }
    sqlx::query_scalar(
        "SELECT EXISTS(SELECT 1 FROM inventory.cancelled_orders WHERE order_id = $1)",
    )
    .bind(order_id)
    .fetch_one(&mut **tx)
    .await
    .map_err(|e| e.to_string())
}
