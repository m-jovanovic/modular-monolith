use crate::orders::features::get_order_by_id::map_order_response;
use crate::orders::features::get_order_by_id::OrderItemResponse;
use crate::orders::features::get_order_by_id::OrderResponse;
use crate::orders::features::permissions::PERM_MANAGE_ORDERS;
use crate::orders::features::permissions::PERM_READ_ORDERS;
use crate::orders::OrdersModule;
use axum::extract::Extension;
use axum::extract::Query;
use axum::extract::State;
use axum::http::StatusCode;
use axum::response::IntoResponse;
use axum::response::Response;
use axum::Json;
use modular_monolith_common_application::PagedList;
use modular_monolith_common_domain::AppError;
use modular_monolith_common_domain::AppResult;
use modular_monolith_common_presentation::api_problem;
use modular_monolith_common_presentation::require_permission;
use modular_monolith_common_presentation::AuthOutcome;
use serde::Deserialize;
use sqlx::PgPool;
use sqlx::Row;
use std::collections::HashMap;
use std::sync::Arc;
use uuid::Uuid;

#[derive(Debug, Clone)]
pub struct GetOrdersQuery {
    pub customer_id: Option<Uuid>,
    pub status: Option<String>,
    pub page: i32,
    pub page_size: i32,
}

pub struct GetOrdersHandler;

impl GetOrdersHandler {
    pub async fn handle(
        pool: &PgPool,
        query: GetOrdersQuery,
    ) -> AppResult<PagedList<OrderResponse>> {
        let page = query.page.max(1);
        let page_size = query.page_size.clamp(1, 100);
        let status = query
            .status
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty());
        query_get_orders(pool, query.customer_id, status, page, page_size).await
    }
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct GetOrdersParams {
    mine_only: Option<bool>,
    status: Option<String>,
    page: Option<i32>,
    page_size: Option<i32>,
}

pub(crate) async fn get_orders(
    State(module): State<Arc<OrdersModule>>,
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

    match GetOrdersHandler::handle(
        &module.pool,
        GetOrdersQuery {
            customer_id: filter_customer_id,
            status: params.status,
            page: params.page.unwrap_or(1),
            page_size: params.page_size.unwrap_or(25),
        },
    )
    .await
    {
        Ok(paged) => (StatusCode::OK, Json(paged)).into_response(),
        Err(err) => api_problem(err),
    }
}

pub(crate) async fn query_get_orders(
    pool: &PgPool,
    customer_id: Option<Uuid>,
    status: Option<&str>,
    page: i32,
    page_size: i32,
) -> AppResult<PagedList<OrderResponse>> {
    let offset = (page - 1) * page_size;
    let total_count: i32 = sqlx::query_scalar(
        r#"SELECT COUNT(*)::int
           FROM orders.orders o
           WHERE ($1::uuid IS NULL OR o.customer_id = $1)
             AND ($2::text IS NULL OR o.status = $2)"#,
    )
    .bind(customer_id)
    .bind(status)
    .fetch_one(pool)
    .await
    .map_err(|e| AppError::failure("Orders.QueryError", e.to_string()))?;

    let heads = sqlx::query(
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
        WHERE ($1::uuid IS NULL OR o.customer_id = $1)
          AND ($2::text IS NULL OR o.status = $2)
        ORDER BY o.created_at_utc DESC
        LIMIT $3 OFFSET $4"#,
    )
    .bind(customer_id)
    .bind(status)
    .bind(page_size as i64)
    .bind(offset as i64)
    .fetch_all(pool)
    .await
    .map_err(|e| AppError::failure("Orders.QueryError", e.to_string()))?;

    if heads.is_empty() {
        return Ok(PagedList::new(Vec::new(), page, page_size, total_count));
    }

    let order_ids: Vec<Uuid> = heads.iter().map(|h| h.get("id")).collect();
    let item_rows = sqlx::query(
        r#"SELECT
            oi.order_id,
            oi.id,
            oi.product_id,
            oi.sku,
            oi.product_name,
            oi.quantity,
            oi.unit_price,
            oi.line_total
        FROM orders.order_items oi
        WHERE oi.order_id = ANY($1)
        ORDER BY oi.sku ASC"#,
    )
    .bind(&order_ids)
    .fetch_all(pool)
    .await
    .map_err(|e| AppError::failure("Orders.QueryError", e.to_string()))?;

    let mut items_by_order: HashMap<Uuid, Vec<OrderItemResponse>> = HashMap::new();
    for r in item_rows {
        let parent_id: Uuid = r.get("order_id");
        items_by_order
            .entry(parent_id)
            .or_default()
            .push(OrderItemResponse {
                id: r.get("id"),
                product_id: r.get("product_id"),
                sku: r.get("sku"),
                product_name: r.get("product_name"),
                quantity: r.get("quantity"),
                unit_price: r.get("unit_price"),
                line_total: r.get("line_total"),
            });
    }

    let responses = heads
        .iter()
        .map(|h| {
            let id: Uuid = h.get("id");
            let items = items_by_order.remove(&id).unwrap_or_default();
            map_order_response(h, items)
        })
        .collect();

    Ok(PagedList::new(responses, page, page_size, total_count))
}
