use std::sync::Arc;

use axum::extract::{Extension, State};
use axum::http::StatusCode;
use axum::response::{IntoResponse, Response};
use axum::Json;
use orbit_common_presentation::{api_problem, require_permission, AuthOutcome};
use orbit_users_application::UsersModuleApi;
use orbit_users_domain::permissions;

pub(crate) async fn get_current_user(
    State(api): State<Arc<UsersModuleApi>>,
    auth: Option<Extension<AuthOutcome>>,
) -> Response {
    let principal = match require_permission(auth.as_ref().map(|e| &e.0), permissions::GET_USER) {
        Ok(p) => p,
        Err(resp) => return resp,
    };
    match api.get_user(principal.user_id).await {
        Ok(resp) => (StatusCode::OK, Json(resp)).into_response(),
        Err(err) => api_problem(err),
    }
}
