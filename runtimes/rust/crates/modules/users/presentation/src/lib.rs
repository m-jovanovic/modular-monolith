use std::sync::Arc;

use axum::extract::{Extension, State};
use axum::http::{header, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::routing::{get, post, put};
use axum::{Json, Router};
use orbit_common_presentation::{
    api_problem, parse_uuid_param, require_permission, ApiJson, AuthOutcome, RawIdPath,
};
use orbit_users_application::{
    ChangeUserRoleCommand, LoginUserCommand, RegisterUserCommand, UpdateUserProfileCommand,
    UsersModuleApi,
};
use orbit_users_domain::{permissions, UserErrors};
use serde::Deserialize;

pub fn users_router(api: Arc<UsersModuleApi>) -> Router {
    Router::new()
        .route("/api/users/register", post(register_user))
        .route("/api/users/login", post(login_user))
        .route("/api/users/me", get(get_current_user))
        .route("/api/users", get(get_users))
        .route("/api/users/me/profile", put(update_profile))
        .route("/api/users/{id}/role", put(change_role))
        .with_state(api)
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct RegisterUserRequest {
    #[serde(default)]
    email: String,
    #[serde(default)]
    password: String,
    #[serde(default)]
    first_name: String,
    #[serde(default)]
    last_name: String,
}

async fn register_user(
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

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct LoginUserRequest {
    #[serde(default)]
    email: String,
    #[serde(default)]
    password: String,
}

async fn login_user(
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

async fn get_current_user(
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

async fn get_users(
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

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct UpdateProfileRequest {
    #[serde(default)]
    first_name: String,
    #[serde(default)]
    last_name: String,
}

async fn update_profile(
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

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct ChangeRoleRequest {
    #[serde(default)]
    role_name: String,
}

async fn change_role(
    State(api): State<Arc<UsersModuleApi>>,
    auth: Option<Extension<AuthOutcome>>,
    axum::extract::Path(raw_id): RawIdPath,
    ApiJson(req): ApiJson<ChangeRoleRequest>,
) -> Response {
    if let Err(resp) = require_permission(auth.as_ref().map(|e| &e.0), permissions::MODIFY_USER) {
        return resp;
    }
    let user_id = match parse_uuid_param(&raw_id, "id") {
        Ok(id) => id,
        Err(resp) => return resp,
    };
    match api
        .change_role(ChangeUserRoleCommand {
            user_id,
            role_name: req.role_name,
        })
        .await
    {
        Ok(()) => StatusCode::NO_CONTENT.into_response(),
        Err(err) => api_problem(err),
    }
}
