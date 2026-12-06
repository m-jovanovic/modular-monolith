use crate::inventory::features::permissions::PERM_MODIFY_INVENTORY;
use crate::inventory::InventoryModule;
use axum::extract::Extension;
use axum::extract::State;
use axum::response::IntoResponse;
use axum::response::Response;
use axum::Json;
use chrono::DateTime;
use chrono::Utc;
use modular_monolith_common_domain::iso_utc;
use modular_monolith_common_domain::AppError;
use modular_monolith_common_domain::AppResult;
use modular_monolith_common_presentation::api_problem;
use modular_monolith_common_presentation::require_permission;
use modular_monolith_common_presentation::AuthOutcome;
use serde::Serialize;
use sqlx::PgPool;
use sqlx::Row;
use std::sync::Arc;
use uuid::Uuid;

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct PurchaseOrderResponse {
    pub id: Uuid,
    pub product_id: Uuid,
    pub sku: String,
    pub product_name: String,
    pub supplier: String,
    pub ordered_quantity: i32,
    pub received_quantity: i32,
    pub status: String,
    #[serde(with = "iso_utc")]
    pub created_at_utc: DateTime<Utc>,
    #[serde(with = "iso_utc")]
    pub updated_at_utc: DateTime<Utc>,
}

pub struct GetPurchaseOrdersHandler;

impl GetPurchaseOrdersHandler {
    pub async fn handle(pool: &PgPool) -> AppResult<Vec<PurchaseOrderResponse>> {
        query_get_purchase_orders(pool).await
    }
}

pub(crate) async fn get_purchase_orders(
    State(module): State<Arc<InventoryModule>>,
    auth: Option<Extension<AuthOutcome>>,
) -> Response {
    if let Err(resp) = require_permission(auth.as_ref().map(|ext| &ext.0), PERM_MODIFY_INVENTORY) {
        return resp;
    }

    match GetPurchaseOrdersHandler::handle(&module.pool).await {
        Ok(orders) => Json(orders).into_response(),
        Err(err) => api_problem(err),
    }
}

pub(crate) async fn query_get_purchase_orders(
    pool: &PgPool,
) -> AppResult<Vec<PurchaseOrderResponse>> {
    let rows = sqlx::query(
        r#"SELECT p.id, p.product_id, s.sku, s.product_name, p.supplier, p.ordered_quantity, p.received_quantity,
                  p.status, p.created_at_utc, p.updated_at_utc
           FROM inventory.purchase_orders p
           JOIN inventory.stock_items s ON s.product_id = p.product_id
           ORDER BY p.created_at_utc DESC, p.id"#,
    )
    .fetch_all(pool)
    .await
    .map_err(|e| AppError::failure("Inventory.QueryError", e.to_string()))?;

    Ok(rows
        .iter()
        .map(|r| PurchaseOrderResponse {
            id: r.get("id"),
            product_id: r.get("product_id"),
            sku: r.get("sku"),
            product_name: r.get("product_name"),
            supplier: r.get("supplier"),
            ordered_quantity: r.get("ordered_quantity"),
            received_quantity: r.get("received_quantity"),
            status: r.get("status"),
            created_at_utc: r.get("created_at_utc"),
            updated_at_utc: r.get("updated_at_utc"),
        })
        .collect())
}
