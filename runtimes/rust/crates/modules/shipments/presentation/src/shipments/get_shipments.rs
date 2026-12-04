use std::sync::Arc;

use axum::extract::{Extension, Query, State};
use axum::http::StatusCode;
use axum::response::{IntoResponse, Response};
use axum::Json;
use orbit_common_presentation::{api_problem, require_permission, AuthOutcome};
use orbit_shipments_application::ShipmentsModuleApi;
use serde::Deserialize;

use crate::permissions::PERM_READ_SHIPMENTS;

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
    if let Err(resp) = require_permission(auth.as_ref().map(|e| &e.0), PERM_READ_SHIPMENTS) {
        return resp;
    }
    match api.get_shipments(params.status.as_deref()).await {
        Ok(list) => (StatusCode::OK, Json(list)).into_response(),
        Err(err) => api_problem(err),
    }
}
