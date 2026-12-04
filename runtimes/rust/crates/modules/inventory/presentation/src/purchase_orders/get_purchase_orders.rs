use std::sync::Arc;

use axum::extract::{Extension, State};
use axum::response::{IntoResponse, Response};

use axum::Json;
use orbit_common_presentation::{api_problem, require_permission, AuthOutcome};
use orbit_inventory_application::InventoryModuleApi;

use crate::permissions::PERM_MODIFY_INVENTORY;

pub(crate) async fn get_purchase_orders(
    State(api): State<Arc<InventoryModuleApi>>,
    auth: Option<Extension<AuthOutcome>>,
) -> Response {
    if let Err(resp) = require_permission(auth.as_ref().map(|ext| &ext.0), PERM_MODIFY_INVENTORY) {
        return resp;
    }

    match api.get_purchase_orders().await {
        Ok(orders) => Json(orders).into_response(),
        Err(err) => api_problem(err),
    }
}
