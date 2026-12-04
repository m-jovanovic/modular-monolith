use std::sync::Arc;

use axum::extract::{Extension, State};
use axum::http::StatusCode;
use axum::response::{IntoResponse, Response};
use axum::Json;
use orbit_common_presentation::{api_problem, require_permission, AuthOutcome};
use orbit_orders_application::OrdersModuleApi;

use crate::permissions::{PERM_MANAGE_ORDERS, PERM_READ_ORDERS};

pub(crate) async fn get_orders_overview(
    State(api): State<Arc<OrdersModuleApi>>,
    auth: Option<Extension<AuthOutcome>>,
) -> Response {
    let principal = match require_permission(auth.as_ref().map(|e| &e.0), PERM_READ_ORDERS) {
        Ok(principal) => principal,
        Err(resp) => return resp,
    };
    let owner = (!principal.has_permission(PERM_MANAGE_ORDERS)).then_some(principal.user_id);
    match api.get_overview(owner).await {
        Ok(overview) => (StatusCode::OK, Json(overview)).into_response(),
        Err(err) => api_problem(err),
    }
}
