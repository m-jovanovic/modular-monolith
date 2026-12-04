use async_trait::async_trait;
use orbit_common_application::PermissionsResponse;
use orbit_common_domain::OrbitResult;
use uuid::Uuid;

use crate::users::get_user::UserResponse;

#[async_trait]
pub trait UsersReadRepository: Send + Sync {
    async fn get_user_by_id(&self, user_id: Uuid) -> OrbitResult<Option<UserResponse>>;
    async fn get_all_users(&self) -> OrbitResult<Vec<UserResponse>>;
    async fn get_permissions_by_identity_id(
        &self,
        identity_id: &str,
    ) -> OrbitResult<Option<PermissionsResponse>>;
}
