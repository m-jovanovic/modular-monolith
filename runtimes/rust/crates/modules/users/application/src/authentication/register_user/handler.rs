use orbit_common_application::{DateTimeProvider, Validator};
use orbit_common_domain::OrbitResult;
use orbit_users_domain::{Role, User, UserErrors};
use uuid::Uuid;

use crate::abstractions::{PasswordHasher, UsersRepository};

use super::RegisterUserCommand;

pub struct RegisterUserHandler;

impl RegisterUserHandler {
    pub async fn handle(
        repo: &dyn UsersRepository,
        hasher: &dyn PasswordHasher,
        clock: &dyn DateTimeProvider,
        cmd: RegisterUserCommand,
    ) -> OrbitResult<Uuid> {
        let mut v = Validator::new();
        v.not_empty(&cmd.email, "Email");
        v.email(&cmd.email, "Email");
        v.max_len(&cmd.email, 256, "Email");
        v.not_empty(&cmd.password, "Password");
        v.min_len(&cmd.password, 8, "Password");
        v.max_len(&cmd.password, 128, "Password");
        v.not_empty(&cmd.first_name, "FirstName");
        v.max_len(&cmd.first_name, 100, "FirstName");
        v.not_empty(&cmd.last_name, "LastName");
        v.max_len(&cmd.last_name, 100, "LastName");
        v.finish()?;

        let normalized_email = cmd.email.trim().to_ascii_lowercase();
        if repo.exists_by_email(&normalized_email).await? {
            return Err(UserErrors::email_already_in_use());
        }

        let target_role = match cmd.role_name.as_deref().map(str::trim) {
            None | Some("") => Role::Customer,
            Some(role_str) => {
                Role::from_name(role_str).ok_or_else(|| UserErrors::invalid_role(role_str))?
            }
        };

        let password_hash = hasher.hash(&cmd.password);
        let mut user = User::create(
            &normalized_email,
            &cmd.first_name,
            &cmd.last_name,
            password_hash,
            target_role,
            clock.utc_now(),
        )?;
        let events = user.take_domain_events();
        repo.insert(&user, &events).await?;
        Ok(user.id)
    }
}
