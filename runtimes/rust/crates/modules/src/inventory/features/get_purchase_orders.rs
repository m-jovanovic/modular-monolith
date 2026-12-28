use crate::inventory::features::permissions::PERM_MODIFY_INVENTORY;
use crate::inventory::InventoryModule;
use axum::extract::Extension;
use axum::extract::State;
use axum::response::IntoResponse;
use axum::response::Response;
use axum::Json;
use chrono::DateTime;
use chrono::Utc;
use modular_monolith_common::database::where_clause;
use modular_monolith_common::domain::iso_utc;
use modular_monolith_common::domain::AppError;
use modular_monolith_common::domain::AppResult;
use modular_monolith_common::kernel::{normalize_paging, PagedList};
use modular_monolith_common::web::api_problem;
use modular_monolith_common::web::require_permission;
use modular_monolith_common::web::ApiQuery;
use modular_monolith_common::web::AuthOutcome;
use serde::Deserialize;
use serde::Serialize;
use sqlx::Row;
use sqlx::{AssertSqlSafe, PgPool};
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
    pub async fn handle(
        pool: &PgPool,
        status: Option<&str>,
        search: Option<&str>,
        page: Option<i32>,
        page_size: Option<i32>,
    ) -> AppResult<PagedList<PurchaseOrderResponse>> {
        let (page, page_size, offset) = normalize_paging(page, page_size);
        let search = search
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(|s| format!("%{s}%"));
        let status = status.map(str::trim).filter(|s| !s.is_empty());
        let mut filters = Vec::new();
        match status {
            Some("Outstanding") => filters.push("p.status IN ('Open', 'PartiallyReceived')"),
            Some(_) => filters.push("p.status = $4"),
            None => {}
        }
        let count_join = if search.is_some() {
            // Search both the displayed PO-<first8>-<last8> and its original prefix.
            filters.push("(s.sku || ' ' || p.supplier || ' ' || s.product_name || ' PO-' || left(p.id::text, 8) || '-' || right(p.id::text, 8)) COLLATE pg_c_utf8 ILIKE $1");
            "JOIN inventory.stock_items s ON s.product_id = p.product_id"
        } else {
            ""
        };
        let filter = where_clause(&filters);
        let rows = sqlx::query(AssertSqlSafe(format!(
            r#"SELECT t.total_count, page.*
               FROM (
                   SELECT COUNT(*) AS total_count
                   FROM inventory.purchase_orders p {count_join} {filter}
               ) t
               LEFT JOIN (
                   SELECT p.id, p.product_id, s.sku, s.product_name, p.supplier, p.ordered_quantity,
                          p.received_quantity, p.status, p.created_at_utc, p.updated_at_utc
                   FROM inventory.purchase_orders p
                   JOIN inventory.stock_items s ON s.product_id = p.product_id
                   {filter}
                   ORDER BY p.created_at_utc DESC, p.id DESC
                   LIMIT $2 OFFSET $3
               ) page ON true
               ORDER BY page.created_at_utc DESC, page.id DESC"#
        )))
        .bind(&search)
        .bind(i64::from(page_size))
        .bind(offset)
        .bind(status)
        .fetch_all(pool)
        .await
        .map_err(|e| AppError::failure("Inventory.QueryError", e.to_string()))?;

        let total_count: i64 = rows[0].get("total_count");
        let items = rows
            .iter()
            .filter(|r| r.get::<Option<Uuid>, _>("id").is_some())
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
            .collect();
        Ok(PagedList::new(
            items,
            page,
            page_size,
            i32::try_from(total_count).unwrap_or(i32::MAX),
        ))
    }
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct PurchaseOrdersQueryParams {
    status: Option<String>,
    search: Option<String>,
    page: Option<i32>,
    page_size: Option<i32>,
}

pub(crate) async fn get_purchase_orders(
    State(module): State<Arc<InventoryModule>>,
    auth: Option<Extension<AuthOutcome>>,
    ApiQuery(params): ApiQuery<PurchaseOrdersQueryParams>,
) -> Response {
    if let Err(resp) = require_permission(auth.as_ref().map(|ext| &ext.0), PERM_MODIFY_INVENTORY) {
        return resp;
    }

    match GetPurchaseOrdersHandler::handle(
        &module.pool,
        params.status.as_deref(),
        params.search.as_deref(),
        params.page,
        params.page_size,
    )
    .await
    {
        Ok(orders) => Json(orders).into_response(),
        Err(err) => api_problem(err),
    }
}
