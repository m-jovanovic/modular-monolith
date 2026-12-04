use orbit_common_application::PermissionsResponse;
use orbit_common_domain::{AppError, OrbitResult};

use crate::abstractions::UsersReadRepository;

pub struct GetUserPermissionsHandler;

impl GetUserPermissionsHandler {
    pub async fn handle(
        read_repo: &dyn UsersReadRepository,
        identity_id: &str,
    ) -> OrbitResult<PermissionsResponse> {
        read_repo
            .get_permissions_by_identity_id(identity_id)
            .await?
            .ok_or_else(|| {
                AppError::not_found(
                    "Users.IdentityNotFound",
                    format!("Active user with identity '{identity_id}' was not found."),
                )
            })
    }
}
