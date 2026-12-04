use std::sync::Arc;

use axum::extract::{Extension, State};
use axum::http::StatusCode;
use axum::response::{IntoResponse, Response};
use axum::Json;
use orbit_common_presentation::{
    api_problem, parse_uuid_param, require_permission, AuthOutcome, RawIdPath,
};
use orbit_shipments_application::ShipmentsModuleApi;

use crate::permissions::PERM_READ_SHIPMENTS;

pub(crate) async fn get_shipment_by_id(
    State(api): State<Arc<ShipmentsModuleApi>>,
    auth: Option<Extension<AuthOutcome>>,
    axum::extract::Path(raw_id): RawIdPath,
) -> Response {
    if let Err(resp) = require_permission(auth.as_ref().map(|e| &e.0), PERM_READ_SHIPMENTS) {
        return resp;
    }
    let id = match parse_uuid_param(&raw_id, "id") {
        Ok(id) => id,
        Err(resp) => return resp,
    };
    match api.get_shipment_by_id(id).await {
        Ok(resp) => (StatusCode::OK, Json(resp)).into_response(),
        Err(err) => api_problem(err),
    }
}
