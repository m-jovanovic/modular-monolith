use orbit_common_application::{DateTimeProvider, Validator};
use orbit_common_domain::OrbitResult;
use orbit_users_domain::{Role, User};
use uuid::Uuid;

use crate::abstractions::UsersRepository;

use super::ProvisionExternalUserCommand;

pub struct ProvisionExternalUserHandler;

impl ProvisionExternalUserHandler {
    pub async fn handle(
        repo: &dyn UsersRepository,
        clock: &dyn DateTimeProvider,
        cmd: ProvisionExternalUserCommand,
    ) -> OrbitResult<Uuid> {
        let mut v = Validator::new();
        v.not_empty(&cmd.identity_id, "IdentityId");
        v.max_len(&cmd.identity_id, 128, "IdentityId");
        v.not_empty(&cmd.email, "Email");
        v.max_len(&cmd.email, 256, "Email");
        v.not_empty(&cmd.first_name, "FirstName");
        v.max_len(&cmd.first_name, 100, "FirstName");
        v.not_empty(&cmd.last_name, "LastName");
        v.max_len(&cmd.last_name, 100, "LastName");
        v.finish()?;

        if let Some(existing) = repo.get_by_identity_id(cmd.identity_id.trim()).await? {
            return Ok(existing.id);
        }

        let normalized_email = cmd.email.trim().to_ascii_lowercase();
        if let Some(mut by_email) = repo.get_by_email(&normalized_email).await? {
            by_email.link_external_identity(&cmd.identity_id);
            let events = by_email.take_domain_events();
            repo.update(&by_email, &events).await?;
            return Ok(by_email.id);
        }

        let mut created = User::create_from_external_identity(
            &cmd.identity_id,
            &normalized_email,
            &cmd.first_name,
            &cmd.last_name,
            Role::Customer,
            clock.utc_now(),
        )?;
        let events = created.take_domain_events();
        repo.insert(&created, &events).await?;
        Ok(created.id)
    }
}
