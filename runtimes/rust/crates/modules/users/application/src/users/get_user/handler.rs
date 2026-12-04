use orbit_common_domain::OrbitResult;
use orbit_users_domain::UserErrors;
use uuid::Uuid;

use crate::abstractions::UsersReadRepository;

use super::UserResponse;

pub struct GetUserHandler;

impl GetUserHandler {
    pub async fn handle(
        read_repo: &dyn UsersReadRepository,
        user_id: Uuid,
    ) -> OrbitResult<UserResponse> {
        read_repo
            .get_user_by_id(user_id)
            .await?
            .ok_or_else(|| UserErrors::not_found(user_id))
    }
}
