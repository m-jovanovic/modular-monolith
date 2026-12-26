use crate::inventory::features::permissions::PERM_MODIFY_INVENTORY;
use crate::inventory::InventoryModule;
use axum::extract::Extension;
use axum::extract::State;
use axum::http::StatusCode;
use axum::response::IntoResponse;
use axum::response::Response;
use axum::Json;
use modular_monolith_common::domain::AppError;
use modular_monolith_common::domain::AppResult;
use modular_monolith_common::web::api_problem;
use modular_monolith_common::web::require_permission;
use modular_monolith_common::web::AuthOutcome;
use serde::Deserialize;
use serde::Serialize;
use sqlx::PgPool;
use sqlx::Row;
use std::sync::Arc;

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct InventoryOverviewResponse {
    pub quantity_on_hand: i64,
    pub quantity_reserved: i64,
    pub available_quantity: i64,
    /// None, like the quantity on order, for a caller who may not read purchase orders.
    pub outstanding_purchase_order_count: Option<i32>,
    pub quantity_on_order: Option<i64>,
}

pub struct GetInventoryOverviewHandler;

impl GetInventoryOverviewHandler {
    pub async fn handle(
        pool: &PgPool,
        include_purchase_orders: bool,
    ) -> AppResult<InventoryOverviewResponse> {
        let row = sqlx::query(
            r#"SELECT s.on_hand, s.reserved, s.on_hand - s.reserved AS available, p.outstanding, p.on_order
            FROM (
                SELECT COALESCE(SUM(quantity_on_hand), 0)::bigint AS on_hand,
                       COALESCE(SUM(quantity_reserved), 0)::bigint AS reserved
                FROM inventory.stock_items
            ) s
            LEFT JOIN (
                SELECT COUNT(*)::int AS outstanding,
                       COALESCE(SUM(ordered_quantity - received_quantity), 0)::bigint AS on_order
                FROM inventory.purchase_orders
                WHERE status IN ('Open', 'PartiallyReceived')
            ) p ON $1::boolean"#,
        )
        .bind(include_purchase_orders)
        .fetch_one(pool)
        .await
        .map_err(|e| AppError::failure("Inventory.OverviewQueryError", e.to_string()))?;

        Ok(InventoryOverviewResponse {
            quantity_on_hand: row.get("on_hand"),
            quantity_reserved: row.get("reserved"),
            available_quantity: row.get("available"),
            outstanding_purchase_order_count: row.get("outstanding"),
            quantity_on_order: row.get("on_order"),
        })
    }
}

pub(crate) async fn get_inventory_overview(
    State(module): State<Arc<InventoryModule>>,
    auth: Option<Extension<AuthOutcome>>,
) -> Response {
    // Stock is public, purchase orders are not: the same rules as their lists.
    let include_purchase_orders =
        require_permission(auth.as_ref().map(|e| &e.0), PERM_MODIFY_INVENTORY).is_ok();
    match GetInventoryOverviewHandler::handle(&module.pool, include_purchase_orders).await {
        Ok(overview) => (StatusCode::OK, Json(overview)).into_response(),
        Err(err) => api_problem(err),
    }
}
