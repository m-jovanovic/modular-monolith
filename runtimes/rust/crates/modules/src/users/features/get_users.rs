use crate::users::domain::permissions;
use crate::users::features::get_user::UserResponse;
use crate::users::UsersModule;
use axum::extract::Extension;
use axum::extract::State;
use axum::http::StatusCode;
use axum::response::IntoResponse;
use axum::response::Response;
use axum::Json;
use modular_monolith_common_domain::AppError;
use modular_monolith_common_domain::AppResult;
use modular_monolith_common_presentation::api_problem;
use modular_monolith_common_presentation::require_permission;
use modular_monolith_common_presentation::AuthOutcome;
use sqlx::PgPool;
use sqlx::Row;
use std::collections::HashMap;
use std::sync::Arc;
use uuid::Uuid;

pub struct GetUsersHandler;

impl GetUsersHandler {
    pub async fn handle(pool: &PgPool) -> AppResult<Vec<UserResponse>> {
        query_get_all_users(pool).await
    }
}

pub(crate) async fn get_users(
    State(module): State<Arc<UsersModule>>,
    auth: Option<Extension<AuthOutcome>>,
) -> Response {
    if let Err(resp) = require_permission(auth.as_ref().map(|e| &e.0), permissions::MODIFY_USER) {
        return resp;
    }
    match GetUsersHandler::handle(&module.pool).await {
        Ok(resp) => (StatusCode::OK, Json(resp)).into_response(),
        Err(err) => api_problem(err),
    }
}

pub(crate) async fn query_get_all_users(pool: &PgPool) -> AppResult<Vec<UserResponse>> {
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
        ORDER BY u.created_at_utc DESC"#,
    )
    .fetch_all(pool)
    .await
    .map_err(|e| AppError::failure("Users.QueryError", e.to_string()))?;

    let mut ordered_ids: Vec<Uuid> = Vec::new();
    let mut map: HashMap<Uuid, UserResponse> = HashMap::new();

    for row in rows {
        let id: Uuid = row.get("id");
        let role_opt: Option<String> = row.get("role_name");
        let entry = map.entry(id).or_insert_with(|| {
            ordered_ids.push(id);
            UserResponse {
                id,
                email: row.get("email"),
                first_name: row.get("first_name"),
                last_name: row.get("last_name"),
                is_active: row.get("is_active"),
                created_at_utc: row.get("created_at_utc"),
                roles: Vec::new(),
            }
        });
        if let Some(role) = role_opt {
            if !role.trim().is_empty() && !entry.roles.contains(&role) {
                entry.roles.push(role);
            }
        }
    }

    let mut out = Vec::with_capacity(ordered_ids.len());
    for id in ordered_ids {
        if let Some(mut u) = map.remove(&id) {
            u.roles.sort();
            out.push(u);
        }
    }
    Ok(out)
}
