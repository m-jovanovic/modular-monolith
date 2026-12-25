use crate::users::domain::permissions;
use crate::users::features::get_user::UserResponse;
use crate::users::UsersModule;
use axum::extract::Extension;
use axum::extract::State;
use axum::http::StatusCode;
use axum::response::IntoResponse;
use axum::response::Response;
use axum::Json;
use modular_monolith_common::database::where_clause;
use modular_monolith_common::domain::AppError;
use modular_monolith_common::domain::AppResult;
use modular_monolith_common::kernel::{normalize_paging, PagedList};
use modular_monolith_common::web::api_problem;
use modular_monolith_common::web::require_permission;
use modular_monolith_common::web::ApiQuery;
use modular_monolith_common::web::AuthOutcome;
use serde::Deserialize;
use sqlx::Row;
use sqlx::{AssertSqlSafe, PgPool};
use std::collections::HashMap;
use std::sync::Arc;
use uuid::Uuid;

pub struct GetUsersHandler;

impl GetUsersHandler {
    pub async fn handle(
        pool: &PgPool,
        query: UsersQueryParams,
    ) -> AppResult<PagedList<UserResponse>> {
        query_get_users(pool, query).await
    }
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct UsersQueryParams {
    search: Option<String>,
    role: Option<String>,
    status: Option<String>,
    page: Option<i32>,
    page_size: Option<i32>,
}

pub(crate) async fn get_users(
    State(module): State<Arc<UsersModule>>,
    auth: Option<Extension<AuthOutcome>>,
    ApiQuery(params): ApiQuery<UsersQueryParams>,
) -> Response {
    if let Err(resp) = require_permission(auth.as_ref().map(|e| &e.0), permissions::MODIFY_USER) {
        return resp;
    }
    match GetUsersHandler::handle(&module.pool, params).await {
        Ok(resp) => (StatusCode::OK, Json(resp)).into_response(),
        Err(err) => api_problem(err),
    }
}

pub(crate) async fn query_get_users(
    pool: &PgPool,
    query: UsersQueryParams,
) -> AppResult<PagedList<UserResponse>> {
    let (page, page_size, offset) = normalize_paging(query.page, query.page_size);
    let given =
        |value: Option<String>| value.map(|s| s.trim().to_owned()).filter(|s| !s.is_empty());
    let search = given(query.search).map(|s| format!("%{s}%"));
    let role = given(query.role);
    let status = given(query.status);
    let mut filters = Vec::new();
    if search.is_some() {
        filters.push("(first_name || ' ' || last_name || ' ' || email) COLLATE pg_c_utf8 ILIKE $1");
    }
    if role.is_some() {
        filters.push("id IN (SELECT r.user_id FROM users.user_roles r WHERE r.role_name = $4)");
    }
    if status.is_some() {
        filters.push("(CASE WHEN is_active THEN 'Active' ELSE 'Deactivated' END) = $5");
    }
    let filter = where_clause(&filters);
    let total_count: i64 = sqlx::query_scalar(AssertSqlSafe(format!(
        "SELECT COUNT(*) FROM users.users {filter}"
    )))
    .bind(&search)
    .bind(i64::from(page_size))
    .bind(offset)
    .bind(&role)
    .bind(&status)
    .fetch_one(pool)
    .await
    .map_err(|e| AppError::failure("Users.QueryError", e.to_string()))?;
    let rows = sqlx::query(AssertSqlSafe(format!(
        r#"SELECT
            u.id,
            u.email,
            u.first_name,
            u.last_name,
            u.is_active,
            u.created_at_utc,
            ur.role_name
        FROM (
            SELECT id, email, first_name, last_name, is_active, created_at_utc
            FROM users.users
            {filter}
            ORDER BY created_at_utc DESC, id DESC
            LIMIT $2 OFFSET $3
        ) u
        LEFT JOIN users.user_roles ur ON ur.user_id = u.id
        ORDER BY u.created_at_utc DESC, u.id DESC"#
    )))
    .bind(&search)
    .bind(i64::from(page_size))
    .bind(offset)
    .bind(&role)
    .bind(&status)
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
    Ok(PagedList::new(
        out,
        page,
        page_size,
        i32::try_from(total_count).unwrap_or(i32::MAX),
    ))
}
