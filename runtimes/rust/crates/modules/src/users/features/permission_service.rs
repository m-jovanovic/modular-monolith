use std::sync::Arc;

use crate::users::features::get_user_permissions::GetUserPermissionsHandler;
use crate::users::features::provision_external_user::{
    ProvisionExternalUserCommand, ProvisionExternalUserHandler,
};
use crate::users::UsersModule;
use async_trait::async_trait;
use modular_monolith_common_application::{
    ExternalIdentityInfo, PermissionService, PermissionsResponse,
};
use modular_monolith_common_domain::AppResult;

/// Implements the common `PermissionService` seam (used by the auth middleware) on top of the users handlers.
pub(crate) struct UsersPermissionService(pub(crate) Arc<UsersModule>);

#[async_trait]
impl PermissionService for UsersPermissionService {
    async fn get_user_permissions(&self, identity_id: &str) -> AppResult<PermissionsResponse> {
        GetUserPermissionsHandler::handle(&self.0.pool, identity_id).await
    }

    async fn get_or_provision_external_user(
        &self,
        ext: ExternalIdentityInfo,
    ) -> AppResult<PermissionsResponse> {
        ProvisionExternalUserHandler::handle(
            &self.0.db,
            self.0.clock.as_ref(),
            ProvisionExternalUserCommand {
                identity_id: ext.identity_id.clone(),
                email: ext.email,
                first_name: ext.first_name,
                last_name: ext.last_name,
            },
        )
        .await?;
        GetUserPermissionsHandler::handle(&self.0.pool, &ext.identity_id).await
    }
}
