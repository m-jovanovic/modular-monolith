use crate::users::features::register_user::{RegisterUserCommand, RegisterUserHandler};
use crate::users::UsersModule;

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
    pub async fn seed_demo_users(&self, users: &[DemoUser<'_>]) {
        for user in users {
            let _ = RegisterUserHandler::handle(
                &self.db,
                self.clock.as_ref(),
                RegisterUserCommand {
                    email: user.email.to_string(),
                    password: user.password.to_string(),
                    first_name: user.first_name.to_string(),
                    last_name: user.last_name.to_string(),
                    role_name: Some(user.role.to_string()),
                },
            )
            .await;
        }
    }
}
