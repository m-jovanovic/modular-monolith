use crate::inventory::features::get_stock_by_product::map_stock_response;
use crate::inventory::InventoryModule;
use axum::extract::Query;
use axum::extract::State;
use axum::http::StatusCode;
use axum::response::IntoResponse;
use axum::response::Response;
use axum::Json;
use chrono::DateTime;
use chrono::Utc;
use modular_monolith_common_domain::iso_utc;
use modular_monolith_common_domain::AppError;
use modular_monolith_common_domain::AppResult;
use modular_monolith_common_presentation::api_problem;
use serde::Deserialize;
use serde::Serialize;
use sqlx::PgPool;
use std::sync::Arc;
use uuid::Uuid;

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StockItemResponse {
    pub id: Uuid,
    pub product_id: Uuid,
    pub sku: String,
    pub product_name: String,
    pub quantity_on_hand: i32,
    pub quantity_reserved: i32,
    pub available_quantity: i32,
    pub reorder_threshold: i32,
    pub is_low_stock: bool,
    pub is_discontinued: bool,
    #[serde(with = "iso_utc")]
    pub updated_at_utc: DateTime<Utc>,
}

pub struct GetStockItemsHandler;

impl GetStockItemsHandler {
    pub async fn handle(pool: &PgPool, low_stock_only: bool) -> AppResult<Vec<StockItemResponse>> {
        query_get_stock_items(pool, low_stock_only).await
    }
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct StockQueryParams {
    low_stock_only: Option<bool>,
}

pub(crate) async fn get_stock_items(
    State(module): State<Arc<InventoryModule>>,
    Query(params): Query<StockQueryParams>,
) -> Response {
    match GetStockItemsHandler::handle(&module.pool, params.low_stock_only.unwrap_or(false)).await {
        Ok(items) => (StatusCode::OK, Json(items)).into_response(),
        Err(err) => api_problem(err),
    }
}

pub(crate) async fn query_get_stock_items(
    pool: &PgPool,
    low_stock_only: bool,
) -> AppResult<Vec<StockItemResponse>> {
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
    .fetch_all(pool)
    .await
    .map_err(|e| AppError::failure("Inventory.QueryError", e.to_string()))?;

    Ok(rows.iter().map(map_stock_response).collect())
}
