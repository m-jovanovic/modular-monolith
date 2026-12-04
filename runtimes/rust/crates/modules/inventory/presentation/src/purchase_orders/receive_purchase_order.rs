use std::sync::Arc;

use axum::extract::{Extension, State};
use axum::http::StatusCode;
use axum::response::{IntoResponse, Response};

use orbit_common_presentation::{
    api_problem, parse_uuid_param, require_permission, ApiJson, AuthOutcome, RawIdPath,
};
use orbit_inventory_application::InventoryModuleApi;
use serde::Deserialize;

use crate::permissions::PERM_MODIFY_INVENTORY;

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct ReceiveRequest {
    quantity: i32,
    receipt_reference: String,
}

pub(crate) async fn receive_purchase_order(
    State(api): State<Arc<InventoryModuleApi>>,
    auth: Option<Extension<AuthOutcome>>,
    axum::extract::Path(raw_id): RawIdPath,
    ApiJson(req): ApiJson<ReceiveRequest>,
) -> Response {
    if let Err(resp) = require_permission(auth.as_ref().map(|ext| &ext.0), PERM_MODIFY_INVENTORY) {
        return resp;
    }
    let id = match parse_uuid_param(&raw_id, "id") {
        Ok(id) => id,
        Err(resp) => return resp,
    };
    match api
        .receive_purchase_order(id, req.quantity, &req.receipt_reference)
        .await
    {
        Ok(()) => StatusCode::NO_CONTENT.into_response(),
        Err(err) => api_problem(err),
    }
}
