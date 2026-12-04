use std::sync::Arc;

use axum::extract::{Extension, State};
use axum::http::StatusCode;
use axum::response::{IntoResponse, Response};
use orbit_common_presentation::{
    api_problem, parse_uuid_param, require_permission, AuthOutcome, OptionalJson, RawIdPath,
};
use orbit_orders_application::OrdersModuleApi;
use serde::Deserialize;

use crate::permissions::{PERM_CREATE_ORDERS, PERM_MANAGE_ORDERS};

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct CancelOrderRequest {
    reason: Option<String>,
}

pub(crate) async fn cancel_order(
    State(api): State<Arc<OrdersModuleApi>>,
    auth: Option<Extension<AuthOutcome>>,
    axum::extract::Path(raw_id): RawIdPath,
    OptionalJson(req_opt): OptionalJson<CancelOrderRequest>,
) -> Response {
    let principal = match require_permission(auth.as_ref().map(|e| &e.0), PERM_CREATE_ORDERS) {
        Ok(p) => p,
        Err(resp) => return resp,
    };
    let owner = (!principal.has_permission(PERM_MANAGE_ORDERS)).then_some(principal.user_id);
    let id = match parse_uuid_param(&raw_id, "id") {
        Ok(id) => id,
        Err(resp) => return resp,
    };
    let reason = req_opt
        .and_then(|r| r.reason)
        .unwrap_or_else(|| "Cancelled via API".to_string());

    match api.cancel_order(id, &reason, owner).await {
        Ok(()) => StatusCode::NO_CONTENT.into_response(),
        Err(err) => api_problem(err),
    }
}
