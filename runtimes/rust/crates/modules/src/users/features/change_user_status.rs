use crate::users::database::UsersDb;
use crate::users::domain::permissions;
use crate::users::domain::UserErrors;
use crate::users::UsersModule;
use axum::extract::Extension;
use axum::extract::State;
use axum::http::StatusCode;
use axum::response::IntoResponse;
use axum::response::Response;
use modular_monolith_common::auth::permissions_cache_key;
use modular_monolith_common::auth::InMemoryCache;
use modular_monolith_common::domain::AppResult;
use modular_monolith_common::kernel::Validator;
use modular_monolith_common::web::api_problem;
use modular_monolith_common::web::parse_uuid_param;
use modular_monolith_common::web::require_permission;
use modular_monolith_common::web::ApiJson;
use modular_monolith_common::web::AuthOutcome;
use modular_monolith_common::web::RawIdPath;
use serde::Deserialize;
use std::sync::Arc;
use uuid::Uuid;

#[derive(Debug, Clone)]
pub struct ChangeUserStatusCommand {
    pub user_id: Uuid,
    pub is_active: Option<bool>,
}

/// Deactivates a user, who can then neither sign in nor use a token they already have, or activates
/// them again.
pub struct ChangeUserStatusHandler;

impl ChangeUserStatusHandler {
    pub async fn handle(
        db: &UsersDb,
        cache: &InMemoryCache,
        cmd: ChangeUserStatusCommand,
    ) -> AppResult<()> {
        let mut v = Validator::new();
        v.not_nil_uuid(cmd.user_id, "UserId");
        v.check(
            cmd.is_active.is_some(),
            "IsActive.NotEmpty",
            "'IsActive' must not be empty.",
        );
        v.finish()?;

        let is_active = cmd.is_active == Some(true);
        let identity_id = db
            .in_tx(async {
                let other_administrators = db.lock_other_administrators(cmd.user_id).await?;
                // Locked, and only the status is written: a concurrent profile update is never
                // overwritten with the names read here.
                let Some(mut user) = db.get_by_id_for_update(cmd.user_id).await? else {
                    return Err(UserErrors::not_found(cmd.user_id));
                };
                if !is_active && user.is_active_administrator() && !other_administrators {
                    return Err(UserErrors::last_administrator());
                }
                user.is_active = is_active;
                db.update_status(&user).await?;
                Ok(user.identity_id)
            })
            .await?;
        // Evicted after the commit, so a request in between cannot cache the old permissions again.
        cache.remove(&permissions_cache_key(&identity_id));
        Ok(())
    }
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct ChangeStatusRequest {
    is_active: Option<bool>,
}

pub(crate) async fn change_status(
    State(module): State<Arc<UsersModule>>,
    auth: Option<Extension<AuthOutcome>>,
    axum::extract::Path(raw_id): RawIdPath,
    ApiJson(req): ApiJson<ChangeStatusRequest>,
) -> Response {
    if let Err(resp) = require_permission(auth.as_ref().map(|e| &e.0), permissions::MODIFY_USER) {
        return resp;
    }
    let user_id = match parse_uuid_param(&raw_id, "id") {
        Ok(id) => id,
        Err(resp) => return resp,
    };
    match ChangeUserStatusHandler::handle(
        &module.db,
        &module.cache,
        ChangeUserStatusCommand {
            user_id,
            is_active: req.is_active,
        },
    )
    .await
    {
        Ok(()) => StatusCode::NO_CONTENT.into_response(),
        Err(err) => api_problem(err),
    }
}
