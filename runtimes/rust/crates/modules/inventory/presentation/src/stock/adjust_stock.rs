use std::sync::Arc;

use axum::extract::{Extension, State};
use axum::http::StatusCode;
use axum::response::{IntoResponse, Response};
use orbit_common_presentation::{
    api_problem, parse_uuid_param, require_permission, ApiJson, AuthOutcome, RawIdPath,
};
use orbit_inventory_application::{AdjustStockCommand, InventoryModuleApi};
use serde::Deserialize;

use crate::permissions::PERM_MODIFY_INVENTORY;

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct AdjustStockRequest {
    quantity_delta: i32,
    reorder_threshold: Option<i32>,
    #[serde(default)]
    reason: String,
}

pub(crate) async fn adjust_stock(
    State(api): State<Arc<InventoryModuleApi>>,
    auth: Option<Extension<AuthOutcome>>,
    axum::extract::Path(raw_product_id): RawIdPath,
    ApiJson(req): ApiJson<AdjustStockRequest>,
) -> Response {
    if let Err(resp) = require_permission(auth.as_ref().map(|e| &e.0), PERM_MODIFY_INVENTORY) {
        return resp;
    }
    let product_id = match parse_uuid_param(&raw_product_id, "productId") {
        Ok(id) => id,
        Err(resp) => return resp,
    };
    match api
        .adjust_stock(AdjustStockCommand {
            product_id,
            quantity_delta: req.quantity_delta,
            reorder_threshold: req.reorder_threshold,
            reason: req.reason,
        })
        .await
    {
        Ok(()) => StatusCode::NO_CONTENT.into_response(),
        Err(err) => api_problem(err),
    }
}
