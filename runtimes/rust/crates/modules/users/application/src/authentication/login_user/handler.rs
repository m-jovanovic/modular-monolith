use orbit_common_application::Validator;
use orbit_common_domain::OrbitResult;
use orbit_users_domain::UserErrors;

use crate::abstractions::{
    JwtTokenProvider, PasswordHasher, UsersReadRepository, UsersRepository,
};

use super::{AuthTokenResponse, LoginUserCommand};

pub struct LoginUserHandler;

impl LoginUserHandler {
    pub async fn handle(
        repo: &dyn UsersRepository,
        read_repo: &dyn UsersReadRepository,
        hasher: &dyn PasswordHasher,
        jwt_provider: &dyn JwtTokenProvider,
        cmd: LoginUserCommand,
    ) -> OrbitResult<AuthTokenResponse> {
        let mut v = Validator::new();
        v.not_empty(&cmd.email, "Email");
        v.email(&cmd.email, "Email");
        v.not_empty(&cmd.password, "Password");
        v.finish()?;

        const DUMMY_ARGON2ID_HASH: &str =
            "$argon2id$v=19$m=19456,t=2,p=1$AAECAwQFBgcICQoLDA0ODw$ZQGE5cINHkJEr8WLJJ+pZuuJIGyZXKzd6vwppSnqIYE";

        let normalized_email = cmd.email.trim().to_ascii_lowercase();
        let Some(mut user) = repo.get_by_email(&normalized_email).await? else {
            let _ = hasher.verify(&cmd.password, DUMMY_ARGON2ID_HASH);
            return Err(UserErrors::invalid_credentials());
        };
        let Some(ref stored_hash) = user.password_hash else {
            let _ = hasher.verify(&cmd.password, DUMMY_ARGON2ID_HASH);
            return Err(UserErrors::invalid_credentials());
        };
        if stored_hash.trim().is_empty() || !hasher.verify(&cmd.password, stored_hash) {
            return Err(UserErrors::invalid_credentials());
        }
        if !user.is_active {
            return Err(UserErrors::deactivated());
        }
        if !stored_hash.starts_with("$argon2id$") {
            user.password_hash = Some(hasher.hash(&cmd.password));
            repo.update(&user, &[]).await?;
        }

        let mut roles: Vec<String> = user.roles.iter().map(|r| r.as_str().to_string()).collect();
        roles.sort();

        let token =
            jwt_provider.create_token(user.id, &user.identity_id, &user.email, &roles)?;

        let mut permissions = read_repo
            .get_permissions_by_identity_id(&user.identity_id)
            .await?
            .map(|p| p.permissions)
            .unwrap_or_default();
        permissions.sort();

        Ok(AuthTokenResponse {
            access_token: token,
            user_id: user.id,
            email: user.email,
            first_name: user.first_name,
            last_name: user.last_name,
            roles,
            permissions,
        })
    }
}
