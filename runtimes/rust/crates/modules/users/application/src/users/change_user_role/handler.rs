use orbit_common_application::{CacheService, Validator};
use orbit_common_domain::OrbitResult;
use orbit_users_domain::{Role, UserErrors};

use crate::abstractions::UsersRepository;

use super::ChangeUserRoleCommand;

pub struct ChangeUserRoleHandler;

impl ChangeUserRoleHandler {
    pub async fn handle(
        repo: &dyn UsersRepository,
        cache: &dyn CacheService,
        cmd: ChangeUserRoleCommand,
    ) -> OrbitResult<()> {
        let mut v = Validator::new();
        v.not_nil_uuid(cmd.user_id, "UserId");
        v.not_empty(&cmd.role_name, "RoleName");
        v.max_len(&cmd.role_name, 50, "RoleName");
        v.finish()?;

        let Some(role) = Role::from_name(cmd.role_name.trim()) else {
            return Err(UserErrors::invalid_role(&cmd.role_name));
        };
        let Some(mut user) = repo.get_by_id(cmd.user_id).await? else {
            return Err(UserErrors::not_found(cmd.user_id));
        };

        user.set_single_role(role);
        let events = user.take_domain_events();
        repo.update(&user, &events).await?;
        cache
            .remove(&format!("auth:permissions:{}", user.identity_id))
            .await;
        Ok(())
    }
}
