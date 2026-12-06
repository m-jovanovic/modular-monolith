use crate::shipments::features::permissions::PERM_MANAGE_SHIPMENTS;
use crate::shipments::features::permissions::PERM_READ_SHIPMENTS;
use crate::shipments::ShipmentsModule;
use axum::extract::Extension;
use axum::extract::Query;
use axum::extract::State;
use axum::http::StatusCode;
use axum::response::IntoResponse;
use axum::response::Response;
use axum::Json;
use chrono::DateTime;
use chrono::Utc;
use modular_monolith_common_domain::iso_utc;
use modular_monolith_common_domain::iso_utc_opt;
use modular_monolith_common_domain::AppError;
use modular_monolith_common_domain::AppResult;
use modular_monolith_common_presentation::api_problem;
use modular_monolith_common_presentation::require_permission;
use modular_monolith_common_presentation::AuthOutcome;
use serde::Deserialize;
use serde::Serialize;
use sqlx::{PgPool, Row};
use std::collections::HashMap;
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

pub struct GetShipmentsHandler;

impl GetShipmentsHandler {
    pub async fn handle(
        pool: &PgPool,
        status: Option<&str>,
        owner: Option<uuid::Uuid>,
    ) -> AppResult<Vec<ShipmentResponse>> {
        let clean_status = status.map(str::trim).filter(|s| !s.is_empty());
        let heads = sqlx::query(
            r#"SELECT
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
            WHERE ($1::text IS NULL OR s.status = $1) AND ($2::uuid IS NULL OR s.customer_id = $2)
            ORDER BY s.created_at_utc DESC
            LIMIT 100"#,
        )
        .bind(clean_status)
        .bind(owner)
        .fetch_all(pool)
        .await
        .map_err(|e| AppError::failure("Shipments.QueryError", e.to_string()))?;

        if heads.is_empty() {
            return Ok(Vec::new());
        }

        let shipment_ids: Vec<Uuid> = heads.iter().map(|h| h.get("id")).collect();
        let item_rows = sqlx::query(
            r#"SELECT
                si.shipment_id,
                si.id,
                si.product_id,
                si.sku,
                si.product_name,
                si.quantity
            FROM shipments.shipment_items si
            WHERE si.shipment_id = ANY($1)
            ORDER BY si.sku ASC"#,
        )
        .bind(&shipment_ids)
        .fetch_all(pool)
        .await
        .map_err(|e| AppError::failure("Shipments.QueryError", e.to_string()))?;

        let mut items_by_shipment: HashMap<Uuid, Vec<ShipmentItemResponse>> = HashMap::new();
        for r in item_rows {
            let parent_id: Uuid = r.get("shipment_id");
            items_by_shipment
                .entry(parent_id)
                .or_default()
                .push(ShipmentItemResponse {
                    id: r.get("id"),
                    product_id: r.get("product_id"),
                    sku: r.get("sku"),
                    product_name: r.get("product_name"),
                    quantity: r.get("quantity"),
                });
        }

        Ok(heads
            .iter()
            .map(|h| {
                let id: Uuid = h.get("id");
                let items = items_by_shipment.remove(&id).unwrap_or_default();
                map_shipment_response(h, items)
            })
            .collect())
    }
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct ShipmentsQueryParams {
    status: Option<String>,
}

pub(crate) async fn get_shipments(
    State(module): State<Arc<ShipmentsModule>>,
    auth: Option<Extension<AuthOutcome>>,
    Query(params): Query<ShipmentsQueryParams>,
) -> Response {
    let principal = match require_permission(auth.as_ref().map(|e| &e.0), PERM_READ_SHIPMENTS) {
        Ok(p) => p,
        Err(resp) => return resp,
    };
    let owner = (!principal.has_permission(PERM_MANAGE_SHIPMENTS)).then_some(principal.user_id);
    match GetShipmentsHandler::handle(&module.pool, params.status.as_deref(), owner).await {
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
