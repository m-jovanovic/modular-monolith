use crate::users::domain::{Role, UserErrors};
use crate::users::UsersModule;
use axum::extract::State;
use axum::http::StatusCode;
use axum::response::IntoResponse;
use axum::response::Response;
use axum::Json;
use modular_monolith_common::auth::issue_hs512_jwt;
use modular_monolith_common::auth::verify_password_async;
use modular_monolith_common::auth::AuthConfig;
use modular_monolith_common::domain::{AppError, AppResult};
use modular_monolith_common::kernel::Validator;
use modular_monolith_common::web::api_problem;
use modular_monolith_common::web::null_as_empty;
use modular_monolith_common::web::ApiJson;
use serde::Deserialize;
use serde::Serialize;
use sqlx::{PgPool, Row};
use std::sync::Arc;
use uuid::Uuid;

#[derive(Debug, Clone)]
pub struct LoginUserCommand {
    pub email: String,
    pub password: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AuthTokenResponse {
    pub access_token: String,
    pub user_id: Uuid,
    pub email: String,
    pub first_name: String,
    pub last_name: String,
    pub roles: Vec<String>,
    pub permissions: Vec<String>,
}

pub struct LoginUserHandler;

impl LoginUserHandler {
    pub async fn handle(
        pool: &PgPool,
        auth_config: &AuthConfig,
        cmd: LoginUserCommand,
    ) -> AppResult<AuthTokenResponse> {
        let mut v = Validator::new();
        v.not_empty(&cmd.email, "Email");
        v.email(&cmd.email, "Email");
        v.not_empty(&cmd.password, "Password");
        v.finish()?;

        const DUMMY_ARGON2ID_HASH: &str =
            "$argon2id$v=19$m=19456,t=2,p=1$AAECAwQFBgcICQoLDA0ODw$hFDIdEJ2XZhoZoy4PXLzYUEuMaEMBvk96XyNVwczjpY";

        let normalized_email = cmd.email.trim().to_ascii_lowercase();
        let credentials: Option<(Uuid, String, Option<String>)> = sqlx::query_as(
            "SELECT id, identity_id, password_hash FROM users.users WHERE email = $1",
        )
        .bind(normalized_email)
        .fetch_optional(pool)
        .await
        .map_err(|e| AppError::failure("Users.QueryError", e.to_string()))?;
        let Some((user_id, identity_id, Some(stored_hash))) = credentials else {
            let _ = verify_password_async(cmd.password, DUMMY_ARGON2ID_HASH.to_string()).await;
            return Err(UserErrors::invalid_credentials());
        };
        if stored_hash.trim().is_empty() || !verify_password_async(cmd.password, stored_hash).await
        {
            return Err(UserErrors::invalid_credentials());
        }

        // Access may change during password verification. Read the active profile and its grants
        // in one snapshot, including accounts without any grants.
        let profile = sqlx::query(
            r#"SELECT u.email, u.first_name, u.last_name,
                      ARRAY(SELECT r.role_name FROM users.user_roles r
                            WHERE r.user_id = u.id ORDER BY r.role_name) AS roles,
                      ARRAY(SELECT DISTINCT p.permission_code FROM users.user_roles r
                            JOIN users.role_permissions p ON p.role_name = r.role_name
                            WHERE r.user_id = u.id ORDER BY p.permission_code) AS permissions
               FROM users.users u
               WHERE u.id = $1 AND u.identity_id = $2 AND u.is_active"#,
        )
        .bind(user_id)
        .bind(&identity_id)
        .fetch_optional(pool)
        .await
        .map_err(|e| AppError::failure("Users.QueryError", e.to_string()))?
        .ok_or_else(UserErrors::deactivated)?;
        let email: String = profile.get("email");
        let roles: Vec<String> = profile
            .get::<Vec<String>, _>("roles")
            .iter()
            .filter_map(|name| Role::from_name(name))
            .map(|role| role.as_str().to_owned())
            .collect();
        let access_token = issue_hs512_jwt(auth_config, user_id, &identity_id, &email, &roles)?;
        Ok(AuthTokenResponse {
            access_token,
            user_id,
            email,
            first_name: profile.get("first_name"),
            last_name: profile.get("last_name"),
            roles,
            permissions: profile.get("permissions"),
        })
    }
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct LoginUserRequest {
    #[serde(default, deserialize_with = "null_as_empty")]
    email: String,
    #[serde(default, deserialize_with = "null_as_empty")]
    password: String,
}

pub(crate) async fn login_user(
    State(module): State<Arc<UsersModule>>,
    ApiJson(req): ApiJson<LoginUserRequest>,
) -> Result<Response, Response> {
    if module.is_oidc_mode() {
        return Err(api_problem(UserErrors::local_auth_disabled_login()));
    }
    let resp = LoginUserHandler::handle(
        &module.pool,
        &module.auth_config,
        LoginUserCommand {
            email: req.email,
            password: req.password,
        },
    )
    .await
    .map_err(api_problem)?;
    Ok((StatusCode::OK, Json(resp)).into_response())
}
