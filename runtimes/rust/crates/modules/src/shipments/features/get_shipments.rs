use crate::shipments::features::permissions::PERM_MANAGE_SHIPMENTS;
use crate::shipments::features::permissions::PERM_READ_SHIPMENTS;
use crate::shipments::ShipmentsModule;
use axum::extract::Extension;
use axum::extract::State;
use axum::http::StatusCode;
use axum::response::IntoResponse;
use axum::response::Response;
use axum::Json;
use chrono::DateTime;
use chrono::Utc;
use modular_monolith_common::database::{run_table_scan, where_clause};
use modular_monolith_common::domain::iso_utc;
use modular_monolith_common::domain::iso_utc_opt;
use modular_monolith_common::domain::AppError;
use modular_monolith_common::domain::AppResult;
use modular_monolith_common::kernel::{normalize_paging, PagedList};
use modular_monolith_common::web::api_problem;
use modular_monolith_common::web::require_permission;
use modular_monolith_common::web::ApiQuery;
use modular_monolith_common::web::AuthOutcome;
use serde::Deserialize;
use serde::Serialize;
use sqlx::{AssertSqlSafe, PgPool, Row};
use std::sync::Arc;
use uuid::Uuid;

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ShipmentItemResponse {
    pub id: Uuid,
    pub product_id: Uuid,
    pub sku: String,
    pub product_name: String,
    pub quantity: i32,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ShipmentResponse {
    pub id: Uuid,
    pub shipment_number: String,
    pub order_id: Uuid,
    pub order_number: String,
    pub recipient_name: String,
    pub shipping_street: String,
    pub shipping_city: String,
    pub shipping_country: String,
    pub shipping_postal_code: String,
    pub status: String,
    pub carrier: Option<String>,
    pub tracking_code: Option<String>,
    #[serde(with = "iso_utc")]
    pub created_at_utc: DateTime<Utc>,
    #[serde(with = "iso_utc_opt")]
    pub dispatched_at_utc: Option<DateTime<Utc>>,
    #[serde(with = "iso_utc_opt")]
    pub delivered_at_utc: Option<DateTime<Utc>>,
    pub items: Vec<ShipmentItemResponse>,
}

/// Joined after a shipment row source: its lines as one array per column, in SKU order, so a read
/// returns the shipment and its lines in one statement. No lines (or no page row) yields NULLs.
macro_rules! shipment_items_lateral {
    ($shipment_id:literal) => {
        concat!(
            "LEFT JOIN LATERAL (
                SELECT array_agg(si.id ORDER BY si.sku) AS item_ids,
                       array_agg(si.product_id ORDER BY si.sku) AS item_product_ids,
                       array_agg(si.sku ORDER BY si.sku) AS item_skus,
                       array_agg(si.product_name ORDER BY si.sku) AS item_product_names,
                       array_agg(si.quantity ORDER BY si.sku) AS item_quantities
                FROM shipments.shipment_items si
                WHERE si.shipment_id = ",
            $shipment_id,
            "
            ) i ON true"
        )
    };
}
pub(crate) use shipment_items_lateral;

/// The lines `shipment_items_lateral!` aggregated onto `row`.
pub(crate) fn shipment_items_from_row(row: &sqlx::postgres::PgRow) -> Vec<ShipmentItemResponse> {
    let ids: Option<Vec<Uuid>> = row.get("item_ids");
    let Some(ids) = ids else {
        return Vec::new();
    };
    let product_ids: Vec<Uuid> = row.get("item_product_ids");
    let skus: Vec<String> = row.get("item_skus");
    let product_names: Vec<String> = row.get("item_product_names");
    let quantities: Vec<i32> = row.get("item_quantities");
    ids.into_iter()
        .zip(product_ids)
        .zip(skus)
        .zip(product_names)
        .zip(quantities)
        .map(
            |((((id, product_id), sku), product_name), quantity)| ShipmentItemResponse {
                id,
                product_id,
                sku,
                product_name,
                quantity,
            },
        )
        .collect()
}

pub struct GetShipmentsHandler;

impl GetShipmentsHandler {
    pub async fn handle(
        pool: &PgPool,
        status: Option<&str>,
        owner: Option<uuid::Uuid>,
        search: Option<&str>,
        page: Option<i32>,
        page_size: Option<i32>,
    ) -> AppResult<PagedList<ShipmentResponse>> {
        let clean_status = status.map(str::trim).filter(|s| !s.is_empty());
        let search = search
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(|s| format!("%{s}%"));
        let (page, page_size, offset) = normalize_paging(page, page_size);
        let mut filters = Vec::new();
        if clean_status.is_some() {
            filters.push("s.status = $1");
        }
        if owner.is_some() {
            filters.push("s.customer_id = $2");
        }
        if search.is_some() {
            filters.push(
                "(s.order_number || ' ' || s.shipment_number || ' ' || s.recipient_name) COLLATE pg_c_utf8 ILIKE $5",
            );
        }
        let filter = where_clause(&filters);
        // No index serves a search, so it reads every row that the other filters leave. It does that
        // once, for the count and the page together. A page query of its own would walk the rows newest
        // first until the page is full, which is much slower than a parallel scan when few rows match.
        let (found_ids, lateral, paged) = if search.is_some() {
            (
                ", array_agg(s.id ORDER BY s.created_at_utc DESC, s.id DESC) AS ids",
                "LATERAL",
                "WHERE s.id = ANY(ARRAY(SELECT unnest(t.ids) LIMIT $3 OFFSET $4))".to_string(),
            )
        } else {
            (
                "",
                "",
                format!("{filter} ORDER BY s.created_at_utc DESC, s.id DESC LIMIT $3 OFFSET $4"),
            )
        };

        // The count, the page and each shipment's lines in one statement: one round trip, one snapshot.
        // A page past the end still returns the single count row, with NULL shipment columns.
        let sql = format!(
            concat!(
                r#"SELECT t.total_count, p.*, i.*
            FROM (
                SELECT COUNT(*)::int AS total_count {found_ids}
                FROM shipments.shipments s
                {filter}
            ) t
            LEFT JOIN {lateral} (
                SELECT
                    s.id,
                    s.shipment_number,
                    s.order_id,
                    s.order_number,
                    s.recipient_name,
                    s.shipping_street,
                    s.shipping_city,
                    s.shipping_country,
                    s.shipping_postal_code,
                    s.status,
                    s.carrier,
                    s.tracking_code,
                    s.created_at_utc,
                    s.dispatched_at_utc,
                    s.delivered_at_utc
                FROM shipments.shipments s
                {paged}
            ) p ON true
            "#,
                shipment_items_lateral!("p.id"),
                r#"
            ORDER BY p.created_at_utc DESC, p.id DESC"#
            ),
            filter = filter,
            found_ids = found_ids,
            lateral = lateral,
            paged = paged
        );
        let whole_table = search.is_some() && owner.is_none();
        let read = {
            let pool = pool.clone();
            let status = clean_status.map(str::to_owned);
            async move {
                sqlx::query(AssertSqlSafe(sql))
                    .bind(status)
                    .bind(owner)
                    .bind(i64::from(page_size))
                    .bind(offset)
                    .bind(search)
                    .fetch_all(&pool)
                    .await
            }
        };
        let rows = if whole_table {
            run_table_scan(read).await
        } else {
            read.await
        }
        .map_err(|e| AppError::failure("Shipments.QueryError", e.to_string()))?;

        let total_count: i32 = rows.first().map_or(0, |r| r.get("total_count"));
        let shipments = rows
            .iter()
            .filter(|r| r.get::<Option<Uuid>, _>("id").is_some())
            .map(|r| map_shipment_response(r, shipment_items_from_row(r)))
            .collect();
        Ok(PagedList::new(shipments, page, page_size, total_count))
    }
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct ShipmentsQueryParams {
    status: Option<String>,
    search: Option<String>,
    page: Option<i32>,
    page_size: Option<i32>,
}

pub(crate) async fn get_shipments(
    State(module): State<Arc<ShipmentsModule>>,
    auth: Option<Extension<AuthOutcome>>,
    ApiQuery(params): ApiQuery<ShipmentsQueryParams>,
) -> Response {
    let principal = match require_permission(auth.as_ref().map(|e| &e.0), PERM_READ_SHIPMENTS) {
        Ok(p) => p,
        Err(resp) => return resp,
    };
    let owner = (!principal.has_permission(PERM_MANAGE_SHIPMENTS)).then_some(principal.user_id);
    match GetShipmentsHandler::handle(
        &module.pool,
        params.status.as_deref(),
        owner,
        params.search.as_deref(),
        params.page,
        params.page_size,
    )
    .await
    {
        Ok(list) => (StatusCode::OK, Json(list)).into_response(),
        Err(err) => api_problem(err),
    }
}

pub(crate) fn map_shipment_response(
    head: &sqlx::postgres::PgRow,
    items: Vec<ShipmentItemResponse>,
) -> ShipmentResponse {
    ShipmentResponse {
        id: head.get("id"),
        shipment_number: head.get("shipment_number"),
        order_id: head.get("order_id"),
        order_number: head.get("order_number"),
        recipient_name: head.get("recipient_name"),
        shipping_street: head.get("shipping_street"),
        shipping_city: head.get("shipping_city"),
        shipping_country: head.get("shipping_country"),
        shipping_postal_code: head.get("shipping_postal_code"),
        status: head.get("status"),
        carrier: head.get("carrier"),
        tracking_code: head.get("tracking_code"),
        created_at_utc: head.get("created_at_utc"),
        dispatched_at_utc: head.get("dispatched_at_utc"),
        delivered_at_utc: head.get("delivered_at_utc"),
        items,
    }
}
