use std::sync::Arc;

use axum::extract::{Extension, State};
use axum::http::{header, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::Json;
use orbit_common_presentation::{api_problem, require_permission, ApiJson, AuthOutcome};
use orbit_orders_application::{OrdersModuleApi, PlaceOrderCommand, PlaceOrderLineRequest};
use serde::Deserialize;
use uuid::Uuid;

use crate::permissions::PERM_CREATE_ORDERS;

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct OrderLineInput {
    product_id: Uuid,
    quantity: i32,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct PlaceOrderRequest {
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

pub(crate) async fn place_order(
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
