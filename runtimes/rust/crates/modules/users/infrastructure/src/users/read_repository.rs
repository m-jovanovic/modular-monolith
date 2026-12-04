use std::collections::HashMap;

use async_trait::async_trait;
use orbit_common_application::PermissionsResponse;
use orbit_common_domain::{AppError, OrbitResult};
use orbit_users_application::{UserResponse, UsersReadRepository};
use sqlx::{PgPool, Row};
use uuid::Uuid;

pub(crate) struct PgUsersReadRepository {
    pub(crate) pool: PgPool,
}

#[async_trait]
impl UsersReadRepository for PgUsersReadRepository {
    async fn get_user_by_id(&self, user_id: Uuid) -> OrbitResult<Option<UserResponse>> {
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
        .fetch_all(&self.pool)
        .await
        .map_err(|e| AppError::failure("Users.QueryError", e.to_string()))?;

        if rows.is_empty() {
            return Ok(None);
        }

        let first = &rows[0];
        let mut roles: Vec<String> = rows
            .iter()
            .filter_map(|r| r.get::<Option<String>, _>("role_name"))
            .filter(|s| !s.trim().is_empty())
            .collect();
        roles.sort();
        roles.dedup();

        Ok(Some(UserResponse {
            id: first.get("id"),
            email: first.get("email"),
            first_name: first.get("first_name"),
            last_name: first.get("last_name"),
            is_active: first.get("is_active"),
            created_at_utc: first.get("created_at_utc"),
            roles,
        }))
    }

    async fn get_all_users(&self) -> OrbitResult<Vec<UserResponse>> {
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
        .fetch_all(&self.pool)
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

    async fn get_permissions_by_identity_id(
        &self,
        identity_id: &str,
    ) -> OrbitResult<Option<PermissionsResponse>> {
        let rows = sqlx::query(
            r#"SELECT DISTINCT
                u.id AS user_id,
                rp.permission_code AS permission
            FROM users.users u
            JOIN users.user_roles ur ON ur.user_id = u.id
            JOIN users.role_permissions rp ON rp.role_name = ur.role_name
            WHERE u.identity_id = $1 AND u.is_active = TRUE"#,
        )
        .bind(identity_id)
        .fetch_all(&self.pool)
        .await
        .map_err(|e| AppError::failure("Users.PermissionsQueryError", e.to_string()))?;

        if rows.is_empty() {
            return Ok(None);
        }

        let user_id: Uuid = rows[0].get("user_id");
        let mut permissions: Vec<String> = rows
            .into_iter()
            .map(|r| r.get::<String, _>("permission"))
            .collect();
        permissions.sort();
        permissions.dedup();
        Ok(Some(PermissionsResponse {
            user_id,
            permissions,
        }))
    }
}
