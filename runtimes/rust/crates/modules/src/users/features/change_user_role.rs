use crate::users::database::UsersDb;
use crate::users::domain::permissions;
use crate::users::domain::Role;
use crate::users::domain::UserErrors;
use crate::users::UsersModule;
use axum::extract::Extension;
use axum::extract::State;
use axum::http::StatusCode;
use axum::response::IntoResponse;
use axum::response::Response;
use modular_monolith_common_application::CacheService;
use modular_monolith_common_application::Validator;
use modular_monolith_common_domain::AppResult;
use modular_monolith_common_presentation::api_problem;
use modular_monolith_common_presentation::parse_uuid_param;
use modular_monolith_common_presentation::require_permission;
use modular_monolith_common_presentation::ApiJson;
use modular_monolith_common_presentation::AuthOutcome;
use modular_monolith_common_presentation::RawIdPath;
use serde::Deserialize;
use std::sync::Arc;
use uuid::Uuid;

#[derive(Debug, Clone)]
pub struct ChangeUserRoleCommand {
    pub user_id: Uuid,
    pub role_name: String,
}

pub struct ChangeUserRoleHandler;

impl ChangeUserRoleHandler {
    pub async fn handle(
        db: &UsersDb,
        cache: &dyn CacheService,
        cmd: ChangeUserRoleCommand,
    ) -> AppResult<()> {
        let mut v = Validator::new();
        v.not_nil_uuid(cmd.user_id, "UserId");
        v.not_empty(&cmd.role_name, "RoleName");
        v.max_len(&cmd.role_name, 50, "RoleName");
        v.finish()?;

        let Some(role) = Role::from_name(cmd.role_name.trim()) else {
            return Err(UserErrors::invalid_role(&cmd.role_name));
        };
        let Some(mut user) = db.get_by_id(cmd.user_id).await? else {
            return Err(UserErrors::not_found(cmd.user_id));
        };

        user.set_single_role(role);
        let events = user.take_domain_events();
        db.update(&user, &events).await?;
        cache
            .remove(&format!("auth:permissions:{}", user.identity_id))
            .await;
        Ok(())
    }
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct ChangeRoleRequest {
    #[serde(default)]
    role_name: String,
}

pub(crate) async fn change_role(
    State(module): State<Arc<UsersModule>>,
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
    match ChangeUserRoleHandler::handle(
        &module.db,
        module.cache.as_ref(),
        ChangeUserRoleCommand {
            user_id,
            role_name: req.role_name,
        },
    )
    .await
    {
        Ok(()) => StatusCode::NO_CONTENT.into_response(),
        Err(err) => api_problem(err),
    }
}
