use crate::users::domain::Role;
use crate::users::features::register_user::{RegisterUserCommand, RegisterUserHandler};
use crate::users::UsersModule;
use modular_monolith_common::domain::{AppError, AppResult};

/// A demo account the API seeds in development (password-based personas only).
pub struct DemoUser<'a> {
    pub email: &'a str,
    pub password: &'a str,
    pub first_name: &'a str,
    pub last_name: &'a str,
    pub role: &'a str,
}

impl UsersModule {
    /// Registers the demo users; existing accounts are left untouched.
    pub async fn seed_demo_users(&self, users: &[DemoUser<'_>]) -> AppResult<()> {
        for user in users {
            let role = Role::from_name(user.role).ok_or_else(|| {
                AppError::failure("Users.InvalidSeedRole", "Unknown demo user role.")
            })?;
            let registered = RegisterUserHandler::handle_with_role(
                &self.db,
                &self.clock,
                RegisterUserCommand {
                    email: user.email.to_string(),
                    password: user.password.to_string(),
                    first_name: user.first_name.to_string(),
                    last_name: user.last_name.to_string(),
                },
                role,
            )
            .await;
            match registered {
                Err(error) if error.code != "Users.EmailAlreadyInUse" => return Err(error),
                _ => {}
            }
        }
        Ok(())
    }
}
