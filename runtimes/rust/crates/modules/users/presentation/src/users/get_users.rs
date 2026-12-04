use std::sync::Arc;

use axum::extract::{Extension, State};
use axum::http::StatusCode;
use axum::response::{IntoResponse, Response};
use axum::Json;
use orbit_common_presentation::{api_problem, require_permission, AuthOutcome};
use orbit_users_application::UsersModuleApi;
use orbit_users_domain::permissions;

pub(crate) async fn get_users(
    State(api): State<Arc<UsersModuleApi>>,
    auth: Option<Extension<AuthOutcome>>,
) -> Response {
    if let Err(resp) = require_permission(auth.as_ref().map(|e| &e.0), permissions::MODIFY_USER) {
        return resp;
    }
    match api.get_users().await {
        Ok(resp) => (StatusCode::OK, Json(resp)).into_response(),
        Err(err) => api_problem(err),
    }
}
