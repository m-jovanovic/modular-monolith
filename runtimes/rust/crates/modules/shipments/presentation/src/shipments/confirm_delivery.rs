use std::sync::Arc;

use axum::extract::{Extension, State};
use axum::http::StatusCode;
use axum::response::{IntoResponse, Response};
use orbit_common_presentation::{
    api_problem, parse_uuid_param, require_permission, AuthOutcome, RawIdPath,
};
use orbit_shipments_application::ShipmentsModuleApi;

use crate::permissions::PERM_MANAGE_SHIPMENTS;

pub(crate) async fn confirm_delivery(
    State(api): State<Arc<ShipmentsModuleApi>>,
    auth: Option<Extension<AuthOutcome>>,
    axum::extract::Path(raw_id): RawIdPath,
) -> Response {
    if let Err(resp) = require_permission(auth.as_ref().map(|e| &e.0), PERM_MANAGE_SHIPMENTS) {
        return resp;
    }
    let id = match parse_uuid_param(&raw_id, "id") {
        Ok(id) => id,
        Err(resp) => return resp,
    };
    match api.confirm_delivery(id).await {
        Ok(()) => StatusCode::NO_CONTENT.into_response(),
        Err(err) => api_problem(err),
    }
}
