use crate::shipments::domain::ShipmentErrors;
use crate::shipments::features::get_shipments::{
    map_shipment_response, ShipmentItemResponse, ShipmentResponse,
};
use crate::shipments::features::permissions::PERM_MANAGE_SHIPMENTS;
use crate::shipments::features::permissions::PERM_READ_SHIPMENTS;
use crate::shipments::ShipmentsModule;
use axum::extract::Extension;
use axum::extract::State;
use axum::http::StatusCode;
use axum::response::IntoResponse;
use axum::response::Response;
use axum::Json;
use modular_monolith_common_domain::AppError;
use modular_monolith_common_domain::AppResult;
use modular_monolith_common_presentation::api_problem;
use modular_monolith_common_presentation::parse_uuid_param;
use modular_monolith_common_presentation::require_permission;
use modular_monolith_common_presentation::AuthOutcome;
use modular_monolith_common_presentation::RawIdPath;
use sqlx::{PgPool, Row};
use std::sync::Arc;
use uuid::Uuid;

pub struct GetShipmentByIdHandler;

impl GetShipmentByIdHandler {
    pub async fn handle(
        pool: &PgPool,
        shipment_id: Uuid,
        owner: Option<uuid::Uuid>,
    ) -> AppResult<ShipmentResponse> {
        let Some(head) = sqlx::query(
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
            WHERE s.id = $1 AND ($2::uuid IS NULL OR s.customer_id = $2)"#,
        )
        .bind(shipment_id)
        .bind(owner)
        .fetch_optional(pool)
        .await
        .map_err(|e| AppError::failure("Shipments.QueryError", e.to_string()))?
        else {
            return Err(ShipmentErrors::not_found(shipment_id));
        };

        let item_rows = sqlx::query(
            r#"SELECT
                si.id,
                si.product_id,
                si.sku,
                si.product_name,
                si.quantity
            FROM shipments.shipment_items si
            WHERE si.shipment_id = $1
            ORDER BY si.sku ASC"#,
        )
        .bind(shipment_id)
        .fetch_all(pool)
        .await
        .map_err(|e| AppError::failure("Shipments.QueryError", e.to_string()))?;

        let items = item_rows
            .into_iter()
            .map(|r| ShipmentItemResponse {
                id: r.get("id"),
                product_id: r.get("product_id"),
                sku: r.get("sku"),
                product_name: r.get("product_name"),
                quantity: r.get("quantity"),
            })
            .collect();

        Ok(map_shipment_response(&head, items))
    }
}

pub(crate) async fn get_shipment_by_id(
    State(module): State<Arc<ShipmentsModule>>,
    auth: Option<Extension<AuthOutcome>>,
    axum::extract::Path(raw_id): RawIdPath,
) -> Response {
    let principal = match require_permission(auth.as_ref().map(|e| &e.0), PERM_READ_SHIPMENTS) {
        Ok(p) => p,
        Err(resp) => return resp,
    };
    let owner = (!principal.has_permission(PERM_MANAGE_SHIPMENTS)).then_some(principal.user_id);
    let id = match parse_uuid_param(&raw_id, "id") {
        Ok(id) => id,
        Err(resp) => return resp,
    };
    match GetShipmentByIdHandler::handle(&module.pool, id, owner).await {
        Ok(resp) => (StatusCode::OK, Json(resp)).into_response(),
        Err(err) => api_problem(err),
    }
}
