use orbit_common_domain::OrbitResult;

use crate::abstractions::UsersReadRepository;
use crate::users::get_user::UserResponse;

pub struct GetUsersHandler;

impl GetUsersHandler {
    pub async fn handle(read_repo: &dyn UsersReadRepository) -> OrbitResult<Vec<UserResponse>> {
        read_repo.get_all_users().await
    }
}
