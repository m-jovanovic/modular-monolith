use std::sync::Arc;

use axum::extract::{Extension, State};
use axum::http::StatusCode;
use axum::response::{IntoResponse, Response};
use axum::Json;
use orbit_common_presentation::{api_problem, require_permission, AuthOutcome};
use orbit_orders_application::OrdersModuleApi;

use crate::permissions::PERM_READ_ORDERS;

pub(crate) async fn get_orders_overview(
    State(api): State<Arc<OrdersModuleApi>>,
    auth: Option<Extension<AuthOutcome>>,
) -> Response {
    if let Err(resp) = require_permission(auth.as_ref().map(|e| &e.0), PERM_READ_ORDERS) {
        return resp;
    }
    match api.get_overview().await {
        Ok(overview) => (StatusCode::OK, Json(overview)).into_response(),
        Err(err) => api_problem(err),
    }
}
