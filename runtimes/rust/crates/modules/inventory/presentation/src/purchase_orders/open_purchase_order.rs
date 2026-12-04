use std::sync::Arc;

use crate::permissions::PERM_MODIFY_INVENTORY;
use axum::extract::{Extension, State};
use axum::http::StatusCode;
use axum::response::{IntoResponse, Response};
use axum::Json;
use orbit_common_presentation::{api_problem, require_permission, ApiJson, AuthOutcome};
use orbit_inventory_application::InventoryModuleApi;
use serde::Deserialize;
use serde::Serialize;
use uuid::Uuid;

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct OpenedOrder {
    purchase_order_id: Uuid,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct OpenRequest {
    product_id: Uuid,
    supplier: String,
    quantity: i32,
}

pub(crate) async fn open_purchase_order(
    State(api): State<Arc<InventoryModuleApi>>,
    auth: Option<Extension<AuthOutcome>>,

    ApiJson(req): ApiJson<OpenRequest>,
) -> Response {
    if let Err(resp) = require_permission(auth.as_ref().map(|ext| &ext.0), PERM_MODIFY_INVENTORY) {
        return resp;
    }

    match api
        .open_purchase_order(req.product_id, &req.supplier, req.quantity)
        .await
    {
        Ok(id) => (
            StatusCode::CREATED,
            Json(OpenedOrder {
                purchase_order_id: id,
            }),
        )
            .into_response(),
        Err(err) => api_problem(err),
    }
}
