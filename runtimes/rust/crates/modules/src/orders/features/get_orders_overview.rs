use crate::orders::features::permissions::PERM_MANAGE_ORDERS;
use crate::orders::features::permissions::PERM_READ_ORDERS;
use crate::orders::OrdersModule;
use axum::extract::Extension;
use axum::extract::State;
use axum::http::StatusCode;
use axum::response::IntoResponse;
use axum::response::Response;
use axum::Json;
use modular_monolith_common::database::where_clause;
use modular_monolith_common::domain::AppError;
use modular_monolith_common::domain::AppResult;
use modular_monolith_common::web::api_problem;
use modular_monolith_common::web::require_permission;
use modular_monolith_common::web::AuthOutcome;
use rust_decimal::Decimal;
use serde::Deserialize;
use serde::Serialize;
use sqlx::Row;
use sqlx::{AssertSqlSafe, PgPool};
use std::sync::Arc;
use uuid::Uuid;

/// Revenue of one currency: amounts in different currencies are never added together.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CurrencyAmountResponse {
    pub currency: String,
    #[serde(
        serialize_with = "modular_monolith_common::web::json_decimal::serialize",
        deserialize_with = "rust_decimal::serde::arbitrary_precision::deserialize"
    )]
    pub amount: Decimal,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct OrdersOverviewResponse {
    pub total_orders: i32,
    pub pending_stock_count: i32,
    pub confirmed_count: i32,
    pub shipped_count: i32,
    pub delivered_count: i32,
    pub rejected_or_cancelled_count: i32,
    pub confirmed_revenue_by_currency: Vec<CurrencyAmountResponse>,
}

pub struct GetOrdersOverviewHandler;

impl GetOrdersOverviewHandler {
    pub async fn handle(
        pool: &PgPool,
        customer_id: Option<Uuid>,
    ) -> AppResult<OrdersOverviewResponse> {
        query_get_overview(pool, customer_id).await
    }
}

pub(crate) async fn get_orders_overview(
    State(module): State<Arc<OrdersModule>>,
    auth: Option<Extension<AuthOutcome>>,
) -> Response {
    let principal = match require_permission(auth.as_ref().map(|e| &e.0), PERM_READ_ORDERS) {
        Ok(principal) => principal,
        Err(resp) => return resp,
    };
    let owner = (!principal.has_permission(PERM_MANAGE_ORDERS)).then_some(principal.user_id);
    match GetOrdersOverviewHandler::handle(&module.pool, owner).await {
        Ok(overview) => (StatusCode::OK, Json(overview)).into_response(),
        Err(err) => api_problem(err),
    }
}

pub(crate) async fn query_get_overview(
    pool: &PgPool,
    customer_id: Option<Uuid>,
) -> AppResult<OrdersOverviewResponse> {
    let filters: &[&str] = if customer_id.is_some() {
        &["customer_id = $1"]
    } else {
        &[]
    };
    let filter = where_clause(filters);
    // One row per currency, so the counts and the revenue come out of one pass over the orders.
    let sql = format!(
        r#"SELECT
            currency,
            COUNT(*)::int AS total_orders,
            COUNT(*) FILTER (WHERE status = 'PendingStock')::int AS pending_stock_count,
            COUNT(*) FILTER (WHERE status = 'Confirmed')::int AS confirmed_count,
            COUNT(*) FILTER (WHERE status = 'Shipped')::int AS shipped_count,
            COUNT(*) FILTER (WHERE status = 'Delivered')::int AS delivered_count,
            COUNT(*) FILTER (WHERE status IN ('StockRejected', 'CancellationPending', 'Cancelled'))::int AS rejected_or_cancelled_count,
            SUM(total_amount) FILTER (WHERE status IN ('Confirmed', 'Shipped', 'Delivered')) AS confirmed_revenue
        FROM orders.orders {filter}
        GROUP BY currency
        ORDER BY currency"#
    );
    let rows = sqlx::query(AssertSqlSafe(sql))
        .bind(customer_id)
        .fetch_all(pool)
        .await
        .map_err(|e| AppError::failure("Orders.OverviewQueryError", e.to_string()))?;
    let total = |column: &str| rows.iter().map(|r| r.get::<i32, _>(column)).sum();

    Ok(OrdersOverviewResponse {
        total_orders: total("total_orders"),
        pending_stock_count: total("pending_stock_count"),
        confirmed_count: total("confirmed_count"),
        shipped_count: total("shipped_count"),
        delivered_count: total("delivered_count"),
        rejected_or_cancelled_count: total("rejected_or_cancelled_count"),
        confirmed_revenue_by_currency: rows
            .iter()
            .filter_map(|r| {
                Some(CurrencyAmountResponse {
                    currency: r.get("currency"),
                    amount: r.get::<Option<Decimal>, _>("confirmed_revenue")?,
                })
            })
            .collect(),
    })
}
