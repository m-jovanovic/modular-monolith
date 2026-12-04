use std::sync::Arc;

use async_trait::async_trait;
use orbit_common_application::{ExternalIdentityInfo, PermissionService, PermissionsResponse};
use orbit_common_domain::OrbitResult;
use orbit_users_application::{ProvisionExternalUserCommand, UsersModuleApi};

pub(crate) struct UsersPermissionService {
    pub(crate) api: Arc<UsersModuleApi>,
}

#[async_trait]
impl PermissionService for UsersPermissionService {
    async fn get_user_permissions(&self, identity_id: &str) -> OrbitResult<PermissionsResponse> {
        self.api.get_user_permissions(identity_id).await
    }

    async fn get_or_provision_external_user(
        &self,
        ext: ExternalIdentityInfo,
    ) -> OrbitResult<PermissionsResponse> {
        self.api
            .provision_external_user(ProvisionExternalUserCommand {
                identity_id: ext.identity_id.clone(),
                email: ext.email,
                first_name: ext.first_name,
                last_name: ext.last_name,
            })
            .await?;
        self.api.get_user_permissions(&ext.identity_id).await
    }
}
