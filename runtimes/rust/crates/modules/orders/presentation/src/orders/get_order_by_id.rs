use std::sync::Arc;

use axum::extract::{Extension, State};
use axum::http::StatusCode;
use axum::response::{IntoResponse, Response};
use axum::Json;
use orbit_common_presentation::{
    api_problem, parse_uuid_param, require_permission, AuthOutcome, RawIdPath,
};
use orbit_orders_application::OrdersModuleApi;

use crate::permissions::PERM_READ_ORDERS;

pub(crate) async fn get_order_by_id(
    State(api): State<Arc<OrdersModuleApi>>,
    auth: Option<Extension<AuthOutcome>>,
    axum::extract::Path(raw_id): RawIdPath,
) -> Response {
    if let Err(resp) = require_permission(auth.as_ref().map(|e| &e.0), PERM_READ_ORDERS) {
        return resp;
    }
    let id = match parse_uuid_param(&raw_id, "id") {
        Ok(id) => id,
        Err(resp) => return resp,
    };
    match api.get_order_by_id(id).await {
        Ok(order) => (StatusCode::OK, Json(order)).into_response(),
        Err(err) => api_problem(err),
    }
}
