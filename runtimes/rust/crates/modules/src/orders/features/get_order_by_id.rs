use crate::orders::domain::OrderErrors;
use crate::orders::features::permissions::PERM_MANAGE_ORDERS;
use crate::orders::features::permissions::PERM_READ_ORDERS;
use crate::orders::OrdersModule;
use axum::extract::Extension;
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
use modular_monolith_common_presentation::parse_uuid_param;
use modular_monolith_common_presentation::require_permission;
use modular_monolith_common_presentation::AuthOutcome;
use modular_monolith_common_presentation::RawIdPath;
use rust_decimal::Decimal;
use serde::Deserialize;
use serde::Serialize;
use sqlx::PgPool;
use sqlx::Row;
use std::sync::Arc;
use uuid::Uuid;

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct OrderItemResponse {
    pub id: Uuid,
    pub product_id: Uuid,
    pub sku: String,
    pub product_name: String,
    pub quantity: i32,
    #[serde(with = "rust_decimal::serde::float")]
    pub unit_price: Decimal,
    #[serde(with = "rust_decimal::serde::float")]
    pub line_total: Decimal,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct OrderResponse {
    pub id: Uuid,
    pub order_number: String,
    pub customer_id: Uuid,
    pub customer_name: String,
    pub customer_email: String,
    pub shipping_street: String,
    pub shipping_city: String,
    pub shipping_country: String,
    pub shipping_postal_code: String,
    pub currency: String,
    #[serde(with = "rust_decimal::serde::float")]
    pub total_amount: Decimal,
    pub status: String,
    pub carrier: Option<String>,
    pub tracking_code: Option<String>,
    pub rejection_reason: Option<String>,
    pub cancellation_reason: Option<String>,
    #[serde(with = "iso_utc")]
    pub created_at_utc: DateTime<Utc>,
    #[serde(with = "iso_utc")]
    pub updated_at_utc: DateTime<Utc>,
    pub items: Vec<OrderItemResponse>,
}

pub struct GetOrderByIdHandler;

impl GetOrderByIdHandler {
    pub async fn handle(
        pool: &PgPool,
        order_id: Uuid,
        owner: Option<Uuid>,
    ) -> AppResult<OrderResponse> {
        query_get_order_by_id(pool, order_id)
            .await?
            .filter(|order| owner.is_none_or(|id| id == order.customer_id))
            .ok_or_else(|| OrderErrors::not_found(order_id))
    }
}

pub(crate) async fn get_order_by_id(
    State(module): State<Arc<OrdersModule>>,
    auth: Option<Extension<AuthOutcome>>,
    axum::extract::Path(raw_id): RawIdPath,
) -> Response {
    let principal = match require_permission(auth.as_ref().map(|e| &e.0), PERM_READ_ORDERS) {
        Ok(p) => p,
        Err(resp) => return resp,
    };
    let owner = (!principal.has_permission(PERM_MANAGE_ORDERS)).then_some(principal.user_id);
    let id = match parse_uuid_param(&raw_id, "id") {
        Ok(id) => id,
        Err(resp) => return resp,
    };
    match GetOrderByIdHandler::handle(&module.pool, id, owner).await {
        Ok(order) => (StatusCode::OK, Json(order)).into_response(),
        Err(err) => api_problem(err),
    }
}

pub(crate) async fn query_get_order_by_id(
    pool: &PgPool,
    order_id: Uuid,
) -> AppResult<Option<OrderResponse>> {
    let Some(head) = sqlx::query(
        r#"SELECT
            o.id,
            o.order_number,
            o.customer_id,
            o.customer_name,
            o.customer_email,
            o.shipping_street,
            o.shipping_city,
            o.shipping_country,
            o.shipping_postal_code,
            o.currency,
            o.total_amount,
            o.status,
            o.carrier,
            o.tracking_code,
            o.rejection_reason,
            o.cancellation_reason,
            o.created_at_utc,
            o.updated_at_utc
        FROM orders.orders o
        WHERE o.id = $1"#,
    )
    .bind(order_id)
    .fetch_optional(pool)
    .await
    .map_err(|e| AppError::failure("Orders.QueryError", e.to_string()))?
    else {
        return Ok(None);
    };

    let item_rows = sqlx::query(
        r#"SELECT
            oi.id,
            oi.product_id,
            oi.sku,
            oi.product_name,
            oi.quantity,
            oi.unit_price,
            oi.line_total
        FROM orders.order_items oi
        WHERE oi.order_id = $1
        ORDER BY oi.sku ASC"#,
    )
    .bind(order_id)
    .fetch_all(pool)
    .await
    .map_err(|e| AppError::failure("Orders.QueryError", e.to_string()))?;

    let items = item_rows
        .into_iter()
        .map(|r| OrderItemResponse {
            id: r.get("id"),
            product_id: r.get("product_id"),
            sku: r.get("sku"),
            product_name: r.get("product_name"),
            quantity: r.get("quantity"),
            unit_price: r.get("unit_price"),
            line_total: r.get("line_total"),
        })
        .collect();

    Ok(Some(map_order_response(&head, items)))
}

pub(crate) fn map_order_response(
    head: &sqlx::postgres::PgRow,
    items: Vec<OrderItemResponse>,
) -> OrderResponse {
    OrderResponse {
        id: head.get("id"),
        order_number: head.get("order_number"),
        customer_id: head.get("customer_id"),
        customer_name: head.get("customer_name"),
        customer_email: head.get("customer_email"),
        shipping_street: head.get("shipping_street"),
        shipping_city: head.get("shipping_city"),
        shipping_country: head.get("shipping_country"),
        shipping_postal_code: head.get("shipping_postal_code"),
        currency: head.get("currency"),
        total_amount: head.get("total_amount"),
        status: head.get("status"),
        carrier: head.get("carrier"),
        tracking_code: head.get("tracking_code"),
        rejection_reason: head.get("rejection_reason"),
        cancellation_reason: head.get("cancellation_reason"),
        created_at_utc: head.get("created_at_utc"),
        updated_at_utc: head.get("updated_at_utc"),
        items,
    }
}
