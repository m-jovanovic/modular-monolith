use std::sync::Arc;

use axum::extract::State;
use axum::http::{header, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::Json;
use orbit_common_presentation::{api_problem, ApiJson};
use orbit_users_application::{RegisterUserCommand, UsersModuleApi};
use orbit_users_domain::UserErrors;
use serde::Deserialize;

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct RegisterUserRequest {
    #[serde(default)]
    email: String,
    #[serde(default)]
    password: String,
    #[serde(default)]
    first_name: String,
    #[serde(default)]
    last_name: String,
}

pub(crate) async fn register_user(
    State(api): State<Arc<UsersModuleApi>>,
    ApiJson(req): ApiJson<RegisterUserRequest>,
) -> Response {
    if api.is_oidc_mode() {
        return api_problem(UserErrors::local_auth_disabled_register());
    }
    match api
        .register_user(RegisterUserCommand {
            email: req.email,
            password: req.password,
            first_name: req.first_name,
            last_name: req.last_name,
            role_name: None,
        })
        .await
    {
        Ok(id) => (
            StatusCode::CREATED,
            [(header::LOCATION, format!("/api/users/{id}"))],
            Json(serde_json::json!({ "userId": id })),
        )
            .into_response(),
        Err(err) => api_problem(err),
    }
}
