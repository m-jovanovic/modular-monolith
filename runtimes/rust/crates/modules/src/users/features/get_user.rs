use crate::users::domain::permissions;
use crate::users::domain::UserErrors;
use crate::users::UsersModule;
use axum::extract::Extension;
use axum::extract::State;
use axum::http::StatusCode;
use axum::response::IntoResponse;
use axum::response::Response;
use axum::Json;
use chrono::DateTime;
use chrono::Utc;
use modular_monolith_common::domain::iso_utc;
use modular_monolith_common::domain::AppError;
use modular_monolith_common::domain::AppResult;
use modular_monolith_common::web::api_problem;
use modular_monolith_common::web::require_permission;
use modular_monolith_common::web::AuthOutcome;
use serde::Serialize;
use sqlx::PgPool;
use sqlx::Row;
use std::sync::Arc;
use uuid::Uuid;

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct UserResponse {
    pub id: Uuid,
    pub email: String,
    pub first_name: String,
    pub last_name: String,
    pub is_active: bool,
    #[serde(with = "iso_utc")]
    pub created_at_utc: DateTime<Utc>,
    pub roles: Vec<String>,
}

pub struct GetUserHandler;

impl GetUserHandler {
    pub async fn handle(pool: &PgPool, user_id: Uuid) -> AppResult<UserResponse> {
        let rows = sqlx::query(
            r#"SELECT
            u.id,
            u.email,
            u.first_name,
            u.last_name,
            u.is_active,
            u.created_at_utc,
            ur.role_name
        FROM users.users u
        LEFT JOIN users.user_roles ur ON ur.user_id = u.id
        WHERE u.id = $1"#,
        )
        .bind(user_id)
        .fetch_all(pool)
        .await
        .map_err(|e| AppError::failure("Users.QueryError", e.to_string()))?;

        UserResponse::from_rows(&rows).ok_or_else(|| UserErrors::not_found(user_id))
    }
}

impl UserResponse {
    pub(super) fn from_rows(rows: &[sqlx::postgres::PgRow]) -> Option<Self> {
        let first = rows.first()?;
        let mut roles: Vec<String> = rows
            .iter()
            .filter_map(|r| r.get::<Option<String>, _>("role_name"))
            .collect();
        roles.sort();

        Some(Self {
            id: first.get("id"),
            email: first.get("email"),
            first_name: first.get("first_name"),
            last_name: first.get("last_name"),
            is_active: first.get("is_active"),
            created_at_utc: first.get("created_at_utc"),
            roles,
        })
    }
}

pub(crate) async fn get_current_user(
    State(module): State<Arc<UsersModule>>,
    auth: Option<Extension<AuthOutcome>>,
) -> Result<Response, Response> {
    let principal = require_permission(auth.as_ref().map(|e| &e.0), permissions::GET_USER)?;
    let resp = GetUserHandler::handle(&module.pool, principal.user_id)
        .await
        .map_err(api_problem)?;
    Ok((StatusCode::OK, Json(resp)).into_response())
}
