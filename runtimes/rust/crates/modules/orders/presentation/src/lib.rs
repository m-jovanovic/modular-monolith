use std::sync::Arc;

use axum::extract::{Extension, Query, State};
use axum::http::{header, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::routing::{get, post};
use axum::{Json, Router};
use orbit_common_presentation::{
    api_problem, parse_uuid_param, require_permission, ApiJson, AuthOutcome, OptionalJson,
    RawIdPath,
};
use orbit_orders_application::{
    GetOrdersQuery, OrdersModuleApi, PlaceOrderCommand, PlaceOrderLineRequest,
};
use serde::Deserialize;
use uuid::Uuid;

const PERM_READ_ORDERS: &str = "orders:read";
const PERM_CREATE_ORDERS: &str = "orders:create";
const PERM_MANAGE_ORDERS: &str = "orders:manage";

pub fn orders_router(api: Arc<OrdersModuleApi>) -> Router {
    Router::new()
        .route("/api/orders", get(get_orders).post(place_order))
        .route("/api/orders/overview", get(get_orders_overview))
        .route("/api/orders/{id}", get(get_order_by_id))
        .route("/api/orders/{id}/cancel", post(cancel_order))
        .with_state(api)
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct OrderLineInput {
    product_id: Uuid,
    quantity: i32,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct PlaceOrderRequest {
    recipient_name: Option<String>,
    #[serde(default)]
    shipping_street: String,
    #[serde(default)]
    shipping_city: String,
    #[serde(default)]
    shipping_country: String,
    #[serde(default)]
    shipping_postal_code: String,
    #[serde(default)]
    items: Vec<OrderLineInput>,
}

async fn place_order(
    State(api): State<Arc<OrdersModuleApi>>,
    auth: Option<Extension<AuthOutcome>>,
    ApiJson(req): ApiJson<PlaceOrderRequest>,
) -> Response {
    let principal = match require_permission(auth.as_ref().map(|e| &e.0), PERM_CREATE_ORDERS) {
        Ok(p) => p,
        Err(resp) => return resp,
    };

    let lines = req
        .items
        .into_iter()
        .map(|i| PlaceOrderLineRequest {
            product_id: i.product_id,
            quantity: i.quantity,
        })
        .collect();

    match api
        .place_order(PlaceOrderCommand {
            customer_id: principal.user_id,
            fallback_email: principal.email.clone(),
            recipient_name: req.recipient_name,
            shipping_street: req.shipping_street,
            shipping_city: req.shipping_city,
            shipping_country: req.shipping_country,
            shipping_postal_code: req.shipping_postal_code,
            items: lines,
        })
        .await
    {
        Ok(order_id) => (
            StatusCode::CREATED,
            [(header::LOCATION, format!("/api/orders/{order_id}"))],
            Json(serde_json::json!({ "orderId": order_id })),
        )
            .into_response(),
        Err(err) => api_problem(err),
    }
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct GetOrdersParams {
    mine_only: Option<bool>,
    status: Option<String>,
    page: Option<i32>,
    page_size: Option<i32>,
}

async fn get_orders(
    State(api): State<Arc<OrdersModuleApi>>,
    auth: Option<Extension<AuthOutcome>>,
    Query(params): Query<GetOrdersParams>,
) -> Response {
    let principal = match require_permission(auth.as_ref().map(|e| &e.0), PERM_READ_ORDERS) {
        Ok(p) => p,
        Err(resp) => return resp,
    };

    let can_manage_all = principal.has_permission(PERM_MANAGE_ORDERS);
    let filter_customer_id = if params.mine_only == Some(true) || !can_manage_all {
        Some(principal.user_id)
    } else {
        None
    };

    match api
        .get_orders(GetOrdersQuery {
            customer_id: filter_customer_id,
            status: params.status,
            page: params.page.unwrap_or(1),
            page_size: params.page_size.unwrap_or(25),
        })
        .await
    {
        Ok(paged) => (StatusCode::OK, Json(paged)).into_response(),
        Err(err) => api_problem(err),
    }
}

async fn get_order_by_id(
    State(api): State<Arc<OrdersModuleApi>>,
    auth: Option<Extension<AuthOutcome>>,
    axum::extract::Path(raw_id): RawIdPath,
) -> Response {
    if let Err(resp) = require_permission(auth.as_ref().map(|e| &e.0), PERM_READ_ORDERS) {
        return resp;
    }
    let id = match parse_uuid_param(&raw_id, "id") {
        Ok(id) => id,
        Err(resp) => return resp,
    };
    match api.get_order_by_id(id).await {
        Ok(order) => (StatusCode::OK, Json(order)).into_response(),
        Err(err) => api_problem(err),
    }
}

async fn get_orders_overview(
    State(api): State<Arc<OrdersModuleApi>>,
    auth: Option<Extension<AuthOutcome>>,
) -> Response {
    if let Err(resp) = require_permission(auth.as_ref().map(|e| &e.0), PERM_READ_ORDERS) {
        return resp;
    }
    match api.get_overview().await {
        Ok(overview) => (StatusCode::OK, Json(overview)).into_response(),
        Err(err) => api_problem(err),
    }
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct CancelOrderRequest {
    reason: Option<String>,
}

async fn cancel_order(
    State(api): State<Arc<OrdersModuleApi>>,
    auth: Option<Extension<AuthOutcome>>,
    axum::extract::Path(raw_id): RawIdPath,
    OptionalJson(req_opt): OptionalJson<CancelOrderRequest>,
) -> Response {
    if let Err(resp) = require_permission(auth.as_ref().map(|e| &e.0), PERM_CREATE_ORDERS) {
        return resp;
    }
    let id = match parse_uuid_param(&raw_id, "id") {
        Ok(id) => id,
        Err(resp) => return resp,
    };
    let reason = req_opt
        .and_then(|r| r.reason)
        .unwrap_or_else(|| "Cancelled via API".to_string());

    match api.cancel_order(id, &reason).await {
        Ok(()) => StatusCode::NO_CONTENT.into_response(),
        Err(err) => api_problem(err),
    }
}
