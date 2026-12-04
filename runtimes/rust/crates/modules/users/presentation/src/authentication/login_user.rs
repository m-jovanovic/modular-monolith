use std::sync::Arc;

use axum::extract::State;
use axum::http::StatusCode;
use axum::response::{IntoResponse, Response};
use axum::Json;
use orbit_common_presentation::{api_problem, ApiJson};
use orbit_users_application::{LoginUserCommand, UsersModuleApi};
use orbit_users_domain::UserErrors;
use serde::Deserialize;

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct LoginUserRequest {
    #[serde(default)]
    email: String,
    #[serde(default)]
    password: String,
}

pub(crate) async fn login_user(
    State(api): State<Arc<UsersModuleApi>>,
    ApiJson(req): ApiJson<LoginUserRequest>,
) -> Response {
    if api.is_oidc_mode() {
        return api_problem(UserErrors::local_auth_disabled_login());
    }
    match api
        .login_user(LoginUserCommand {
            email: req.email,
            password: req.password,
        })
        .await
    {
        Ok(resp) => (StatusCode::OK, Json(resp)).into_response(),
        Err(err) => api_problem(err),
    }
}
