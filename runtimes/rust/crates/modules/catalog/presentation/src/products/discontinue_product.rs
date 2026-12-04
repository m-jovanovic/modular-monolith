use std::sync::Arc;

use axum::extract::{Extension, State};
use axum::http::StatusCode;
use axum::response::{IntoResponse, Response};
use orbit_catalog_application::CatalogModuleApi;
use orbit_common_presentation::{
    api_problem, parse_uuid_param, require_permission, AuthOutcome, RawIdPath,
};

use crate::permissions::PERM_MODIFY_CATALOG;

pub(crate) async fn discontinue_product(
    State(api): State<Arc<CatalogModuleApi>>,
    auth: Option<Extension<AuthOutcome>>,
    axum::extract::Path(raw_id): RawIdPath,
) -> Response {
    if let Err(resp) = require_permission(auth.as_ref().map(|e| &e.0), PERM_MODIFY_CATALOG) {
        return resp;
    }
    let id = match parse_uuid_param(&raw_id, "id") {
        Ok(id) => id,
        Err(resp) => return resp,
    };
    match api.discontinue_product(id).await {
        Ok(()) => StatusCode::NO_CONTENT.into_response(),
        Err(err) => api_problem(err),
    }
}
