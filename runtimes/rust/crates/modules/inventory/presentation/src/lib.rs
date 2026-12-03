use std::sync::Arc;

use axum::extract::{Extension, Query, State};
use axum::http::StatusCode;
use axum::response::{IntoResponse, Response};
use axum::routing::{get, post, put};
use axum::{Json, Router};
use orbit_common_presentation::{
    api_problem, parse_uuid_param, require_permission, ApiJson, AuthOutcome, RawIdPath,
};
use orbit_inventory_application::{AdjustStockCommand, InventoryModuleApi, RestockItemCommand};
use serde::Deserialize;
use uuid::Uuid;

const PERM_READ_INVENTORY: &str = "inventory:read";
const PERM_MODIFY_INVENTORY: &str = "inventory:modify";

pub fn inventory_router(api: Arc<InventoryModuleApi>) -> Router {
    Router::new()
        .route("/api/inventory/stock", get(get_stock_items))
        .route("/api/inventory/stock/{productId}", get(get_stock_by_product))
        .route(
            "/api/inventory/stock/{productId}/restock",
            post(restock_item),
        )
        .route(
            "/api/inventory/stock/{productId}/adjust",
            put(adjust_stock),
        )
        .route("/api/inventory/movements", get(get_stock_movements))
        .with_state(api)
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct StockQueryParams {
    low_stock_only: Option<bool>,
}

async fn get_stock_items(
    State(api): State<Arc<InventoryModuleApi>>,
    Query(params): Query<StockQueryParams>,
) -> Response {
    match api
        .get_stock_items(params.low_stock_only.unwrap_or(false))
        .await
    {
        Ok(items) => (StatusCode::OK, Json(items)).into_response(),
        Err(err) => api_problem(err),
    }
}

async fn get_stock_by_product(
    State(api): State<Arc<InventoryModuleApi>>,
    axum::extract::Path(raw_product_id): RawIdPath,
) -> Response {
    let product_id = match parse_uuid_param(&raw_product_id, "productId") {
        Ok(id) => id,
        Err(resp) => return resp,
    };
    match api.get_stock_by_product(product_id).await {
        Ok(item) => (StatusCode::OK, Json(item)).into_response(),
        Err(err) => api_problem(err),
    }
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct RestockRequest {
    quantity: i32,
    reference: Option<String>,
}

async fn restock_item(
    State(api): State<Arc<InventoryModuleApi>>,
    auth: Option<Extension<AuthOutcome>>,
    axum::extract::Path(raw_product_id): RawIdPath,
    ApiJson(req): ApiJson<RestockRequest>,
) -> Response {
    if let Err(resp) = require_permission(auth.as_ref().map(|e| &e.0), PERM_MODIFY_INVENTORY) {
        return resp;
    }
    let product_id = match parse_uuid_param(&raw_product_id, "productId") {
        Ok(id) => id,
        Err(resp) => return resp,
    };
    match api
        .restock_item(RestockItemCommand {
            product_id,
            quantity: req.quantity,
            reference: req.reference.unwrap_or_default(),
        })
        .await
    {
        Ok(()) => StatusCode::NO_CONTENT.into_response(),
        Err(err) => api_problem(err),
    }
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct AdjustStockRequest {
    quantity_delta: i32,
    reorder_threshold: Option<i32>,
    #[serde(default)]
    reason: String,
}

async fn adjust_stock(
    State(api): State<Arc<InventoryModuleApi>>,
    auth: Option<Extension<AuthOutcome>>,
    axum::extract::Path(raw_product_id): RawIdPath,
    ApiJson(req): ApiJson<AdjustStockRequest>,
) -> Response {
    if let Err(resp) = require_permission(auth.as_ref().map(|e| &e.0), PERM_MODIFY_INVENTORY) {
        return resp;
    }
    let product_id = match parse_uuid_param(&raw_product_id, "productId") {
        Ok(id) => id,
        Err(resp) => return resp,
    };
    match api
        .adjust_stock(AdjustStockCommand {
            product_id,
            quantity_delta: req.quantity_delta,
            reorder_threshold: req.reorder_threshold,
            reason: req.reason,
        })
        .await
    {
        Ok(()) => StatusCode::NO_CONTENT.into_response(),
        Err(err) => api_problem(err),
    }
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct MovementsQueryParams {
    product_id: Option<String>,
    limit: Option<i32>,
}

async fn get_stock_movements(
    State(api): State<Arc<InventoryModuleApi>>,
    auth: Option<Extension<AuthOutcome>>,
    Query(params): Query<MovementsQueryParams>,
) -> Response {
    if let Err(resp) = require_permission(auth.as_ref().map(|e| &e.0), PERM_READ_INVENTORY) {
        return resp;
    }
    let product_id = match params
        .product_id
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        Some(raw) => match Uuid::parse_str(raw) {
            Ok(id) => Some(id),
            Err(_) => {
                return api_problem(orbit_common_domain::AppError::single_validation(
                    "ProductId.Invalid",
                    "Invalid productId UUID parameter.",
                ))
            }
        },
        None => None,
    };

    match api
        .get_stock_movements(product_id, params.limit.unwrap_or(50))
        .await
    {
        Ok(list) => (StatusCode::OK, Json(list)).into_response(),
        Err(err) => api_problem(err),
    }
}
