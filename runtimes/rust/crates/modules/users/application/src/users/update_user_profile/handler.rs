use orbit_common_application::{DateTimeProvider, Validator};
use orbit_common_domain::OrbitResult;
use orbit_users_domain::UserErrors;

use crate::abstractions::UsersRepository;

use super::UpdateUserProfileCommand;

pub struct UpdateUserProfileHandler;

impl UpdateUserProfileHandler {
    pub async fn handle(
        repo: &dyn UsersRepository,
        clock: &dyn DateTimeProvider,
        cmd: UpdateUserProfileCommand,
    ) -> OrbitResult<()> {
        let mut v = Validator::new();
        v.not_nil_uuid(cmd.user_id, "UserId");
        v.not_empty(&cmd.first_name, "FirstName");
        v.max_len(&cmd.first_name, 100, "FirstName");
        v.not_empty(&cmd.last_name, "LastName");
        v.max_len(&cmd.last_name, 100, "LastName");
        v.finish()?;

        let Some(mut user) = repo.get_by_id(cmd.user_id).await? else {
            return Err(UserErrors::not_found(cmd.user_id));
        };
        user.update_profile(&cmd.first_name, &cmd.last_name, clock.utc_now())?;
        let events = user.take_domain_events();
        repo.update(&user, &events).await
    }
}
