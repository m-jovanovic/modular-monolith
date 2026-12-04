use std::sync::Arc;

use axum::extract::{Extension, State};
use axum::http::StatusCode;
use axum::response::{IntoResponse, Response};
use orbit_common_presentation::{api_problem, require_permission, ApiJson, AuthOutcome};
use orbit_users_application::{UpdateUserProfileCommand, UsersModuleApi};
use orbit_users_domain::permissions;
use serde::Deserialize;

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct UpdateProfileRequest {
    #[serde(default)]
    first_name: String,
    #[serde(default)]
    last_name: String,
}

pub(crate) async fn update_profile(
    State(api): State<Arc<UsersModuleApi>>,
    auth: Option<Extension<AuthOutcome>>,
    ApiJson(req): ApiJson<UpdateProfileRequest>,
) -> Response {
    let principal = match require_permission(auth.as_ref().map(|e| &e.0), permissions::GET_USER) {
        Ok(p) => p,
        Err(resp) => return resp,
    };
    match api
        .update_profile(UpdateUserProfileCommand {
            user_id: principal.user_id,
            first_name: req.first_name,
            last_name: req.last_name,
        })
        .await
    {
        Ok(()) => StatusCode::NO_CONTENT.into_response(),
        Err(err) => api_problem(err),
    }
}
