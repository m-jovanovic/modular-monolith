use std::sync::Arc;

use axum::extract::{Extension, State};
use axum::http::StatusCode;
use axum::response::{IntoResponse, Response};
use orbit_common_presentation::{
    api_problem, parse_uuid_param, require_permission, ApiJson, AuthOutcome, RawIdPath,
};
use orbit_users_application::{ChangeUserRoleCommand, UsersModuleApi};
use orbit_users_domain::permissions;
use serde::Deserialize;

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct ChangeRoleRequest {
    #[serde(default)]
    role_name: String,
}

pub(crate) async fn change_role(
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
