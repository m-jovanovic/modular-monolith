use std::sync::Arc;

use axum::extract::{Extension, Query, State};
use axum::http::StatusCode;
use axum::response::{IntoResponse, Response};
use axum::Json;
use orbit_common_presentation::{api_problem, require_permission, AuthOutcome};
use orbit_shipments_application::ShipmentsModuleApi;
use serde::Deserialize;

use crate::permissions::{PERM_MANAGE_SHIPMENTS, PERM_READ_SHIPMENTS};

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct ShipmentsQueryParams {
    status: Option<String>,
}

pub(crate) async fn get_shipments(
    State(api): State<Arc<ShipmentsModuleApi>>,
    auth: Option<Extension<AuthOutcome>>,
    Query(params): Query<ShipmentsQueryParams>,
) -> Response {
    let principal = match require_permission(auth.as_ref().map(|e| &e.0), PERM_READ_SHIPMENTS) {
        Ok(p) => p,
        Err(resp) => return resp,
    };
    let owner = (!principal.has_permission(PERM_MANAGE_SHIPMENTS)).then_some(principal.user_id);
    match api.get_shipments(params.status.as_deref(), owner).await {
        Ok(list) => (StatusCode::OK, Json(list)).into_response(),
        Err(err) => api_problem(err),
    }
}
