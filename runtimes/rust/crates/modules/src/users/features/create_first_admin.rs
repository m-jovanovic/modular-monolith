use crate::users::database::UsersDb;
use crate::users::domain::Role;
use crate::users::domain::UserErrors;
use crate::users::features::register_user::RegisterUserCommand;
use crate::users::features::register_user::RegisterUserHandler;
use modular_monolith_common::auth::verify_password_async;
use modular_monolith_common::domain::AppResult;
use modular_monolith_common::kernel::Clock;
use uuid::Uuid;

/// The operator's configuration. No endpoint sends it. Not `Debug`, so the password cannot be logged.
pub struct CreateFirstAdminCommand {
    pub email: String,
    pub password: String,
}

/// Gives a new installation its first administrator. It does nothing once any active user has the
/// `Admin` role, so the configuration can stay in place.
pub struct CreateFirstAdminHandler;

impl CreateFirstAdminHandler {
    /// Returns true when it created or promoted the administrator, and false when there already is one.
    pub async fn handle(
        db: &UsersDb,
        clock: &Clock,
        cmd: CreateFirstAdminCommand,
    ) -> AppResult<bool> {
        if db.admin_exists().await? {
            return Ok(false);
        }

        let registered = RegisterUserHandler::handle_with_role(
            db,
            clock,
            RegisterUserCommand {
                email: cmd.email.clone(),
                password: cmd.password.clone(),
                first_name: "First".into(),
                last_name: "Administrator".into(),
            },
            Role::Admin,
        )
        .await;
        match registered {
            Ok(_) => return Ok(true),
            Err(err) if err.code == UserErrors::email_already_in_use().code => {}
            Err(err) => return Err(err),
        }

        // Registration is open and emails are not verified, so the email alone proves nothing. Only
        // an account that also has the configured password belongs to the operator.
        let normalized_email = cmd.email.trim().to_ascii_lowercase();
        let Some(user) = db.get_by_email(&normalized_email).await? else {
            return Err(UserErrors::first_admin_email_taken());
        };
        let stored_hash = user.password_hash.unwrap_or_default();
        if !user.is_active || !verify_password_async(cmd.password, stored_hash).await {
            return Err(UserErrors::first_admin_email_taken());
        }
        promote_to_admin(db, user.id).await?;
        Ok(true)
    }
}

/// Replaces an active user's roles with `Admin`. The row stays locked until commit.
pub(crate) async fn promote_to_admin(db: &UsersDb, user_id: Uuid) -> AppResult<()> {
    db.in_tx(async {
        if let Some(mut user) = db.get_by_id_for_update(user_id).await? {
            if user.is_active {
                user.set_single_role(Role::Admin);
                db.replace_roles(&user).await?;
            }
        }
        Ok(())
    })
    .await
}
