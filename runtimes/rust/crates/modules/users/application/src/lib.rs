use std::sync::Arc;

use async_trait::async_trait;
use chrono::{DateTime, Utc};
use orbit_common_application::{
    publish_integration_event, CacheService, DateTimeProvider, EventBus, PermissionsResponse,
    Validator,
};
use orbit_common_domain::{iso_utc, DomainEventEnvelope, OrbitResult};
use orbit_users_domain::{
    Role, User, UserErrors, UserProfileUpdatedDomainEvent, UserRegisteredDomainEvent,
};
use orbit_users_integration_events::{
    UserProfileUpdatedIntegrationEvent, UserRegisteredIntegrationEvent,
};
use serde::{Deserialize, Serialize};
use uuid::Uuid;

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct UserResponse {
    pub id: Uuid,
    pub email: String,
    pub first_name: String,
    pub last_name: String,
    pub is_active: bool,
    #[serde(with = "iso_utc")]
    pub created_at_utc: DateTime<Utc>,
    pub roles: Vec<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AuthTokenResponse {
    pub access_token: String,
    pub user_id: Uuid,
    pub email: String,
    pub first_name: String,
    pub last_name: String,
    pub roles: Vec<String>,
    pub permissions: Vec<String>,
}

pub trait PasswordHasher: Send + Sync {
    fn hash(&self, password: &str) -> String;
    fn verify(&self, password: &str, encoded_hash: &str) -> bool;
}

pub trait JwtTokenProvider: Send + Sync {
    fn create_token(
        &self,
        user_id: Uuid,
        identity_id: &str,
        email: &str,
        roles: &[String],
    ) -> OrbitResult<String>;
}

#[async_trait]
pub trait UsersRepository: Send + Sync {
    async fn get_by_id(&self, id: Uuid) -> OrbitResult<Option<User>>;
    async fn get_by_identity_id(&self, identity_id: &str) -> OrbitResult<Option<User>>;
    async fn get_by_email(&self, email: &str) -> OrbitResult<Option<User>>;
    async fn exists_by_email(&self, email: &str) -> OrbitResult<bool>;
    async fn insert(&self, user: &User, events: &[DomainEventEnvelope]) -> OrbitResult<()>;
    async fn update(&self, user: &User, events: &[DomainEventEnvelope]) -> OrbitResult<()>;
}

#[async_trait]
pub trait UsersReadRepository: Send + Sync {
    async fn get_user_by_id(&self, user_id: Uuid) -> OrbitResult<Option<UserResponse>>;
    async fn get_all_users(&self) -> OrbitResult<Vec<UserResponse>>;
    async fn get_permissions_by_identity_id(
        &self,
        identity_id: &str,
    ) -> OrbitResult<Option<PermissionsResponse>>;
}

#[derive(Debug, Clone)]
pub struct RegisterUserCommand {
    pub email: String,
    pub password: String,
    pub first_name: String,
    pub last_name: String,
    pub role_name: Option<String>,
}

#[derive(Debug, Clone)]
pub struct ProvisionExternalUserCommand {
    pub identity_id: String,
    pub email: String,
    pub first_name: String,
    pub last_name: String,
}

#[derive(Debug, Clone)]
pub struct LoginUserCommand {
    pub email: String,
    pub password: String,
}

#[derive(Debug, Clone)]
pub struct UpdateUserProfileCommand {
    pub user_id: Uuid,
    pub first_name: String,
    pub last_name: String,
}

#[derive(Debug, Clone)]
pub struct ChangeUserRoleCommand {
    pub user_id: Uuid,
    pub role_name: String,
}

pub struct UsersModuleApi {
    repo: Arc<dyn UsersRepository>,
    read_repo: Arc<dyn UsersReadRepository>,
    hasher: Arc<dyn PasswordHasher>,
    jwt_provider: Arc<dyn JwtTokenProvider>,
    cache: Arc<dyn CacheService>,
    clock: Arc<dyn DateTimeProvider>,
    event_bus: Arc<dyn EventBus>,
    is_oidc_mode: bool,
}

impl UsersModuleApi {
    #[allow(clippy::too_many_arguments)]
    pub fn new(
        repo: Arc<dyn UsersRepository>,
        read_repo: Arc<dyn UsersReadRepository>,
        hasher: Arc<dyn PasswordHasher>,
        jwt_provider: Arc<dyn JwtTokenProvider>,
        cache: Arc<dyn CacheService>,
        clock: Arc<dyn DateTimeProvider>,
        event_bus: Arc<dyn EventBus>,
        is_oidc_mode: bool,
    ) -> Self {
        Self {
            repo,
            read_repo,
            hasher,
            jwt_provider,
            cache,
            clock,
            event_bus,
            is_oidc_mode,
        }
    }

    pub fn is_oidc_mode(&self) -> bool {
        self.is_oidc_mode
    }

    pub async fn register_user(&self, cmd: RegisterUserCommand) -> OrbitResult<Uuid> {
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
        if self.repo.exists_by_email(&normalized_email).await? {
            return Err(UserErrors::email_already_in_use());
        }

        let target_role = match cmd.role_name.as_deref().map(str::trim) {
            None | Some("") => Role::Customer,
            Some(role_str) => {
                Role::from_name(role_str).ok_or_else(|| UserErrors::invalid_role(role_str))?
            }
        };

        let password_hash = self.hasher.hash(&cmd.password);
        let mut user = User::create(
            &normalized_email,
            &cmd.first_name,
            &cmd.last_name,
            password_hash,
            target_role,
            self.clock.utc_now(),
        )?;
        let events = user.take_domain_events();
        self.repo.insert(&user, &events).await?;
        Ok(user.id)
    }

    pub async fn provision_external_user(
        &self,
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

        if let Some(existing) = self.repo.get_by_identity_id(cmd.identity_id.trim()).await? {
            return Ok(existing.id);
        }

        let normalized_email = cmd.email.trim().to_ascii_lowercase();
        if let Some(mut by_email) = self.repo.get_by_email(&normalized_email).await? {
            by_email.link_external_identity(&cmd.identity_id);
            let events = by_email.take_domain_events();
            self.repo.update(&by_email, &events).await?;
            return Ok(by_email.id);
        }

        let mut created = User::create_from_external_identity(
            &cmd.identity_id,
            &normalized_email,
            &cmd.first_name,
            &cmd.last_name,
            Role::Customer,
            self.clock.utc_now(),
        )?;
        let events = created.take_domain_events();
        self.repo.insert(&created, &events).await?;
        Ok(created.id)
    }

    pub async fn login_user(&self, cmd: LoginUserCommand) -> OrbitResult<AuthTokenResponse> {
        let mut v = Validator::new();
        v.not_empty(&cmd.email, "Email");
        v.email(&cmd.email, "Email");
        v.not_empty(&cmd.password, "Password");
        v.finish()?;

        const DUMMY_ARGON2ID_HASH: &str =
            "$argon2id$v=19$m=19456,t=2,p=1$AAECAwQFBgcICQoLDA0ODw$ZQGE5cINHkJEr8WLJJ+pZuuJIGyZXKzd6vwppSnqIYE";

        let normalized_email = cmd.email.trim().to_ascii_lowercase();
        let Some(mut user) = self.repo.get_by_email(&normalized_email).await? else {
            let _ = self.hasher.verify(&cmd.password, DUMMY_ARGON2ID_HASH);
            return Err(UserErrors::invalid_credentials());
        };
        let Some(ref stored_hash) = user.password_hash else {
            let _ = self.hasher.verify(&cmd.password, DUMMY_ARGON2ID_HASH);
            return Err(UserErrors::invalid_credentials());
        };
        if stored_hash.trim().is_empty() || !self.hasher.verify(&cmd.password, stored_hash) {
            return Err(UserErrors::invalid_credentials());
        }
        if !user.is_active {
            return Err(UserErrors::deactivated());
        }
        if !stored_hash.starts_with("$argon2id$") {
            user.password_hash = Some(self.hasher.hash(&cmd.password));
            self.repo.update(&user, &[]).await?;
        }

        let mut roles: Vec<String> = user.roles.iter().map(|r| r.as_str().to_string()).collect();
        roles.sort();

        let token =
            self.jwt_provider
                .create_token(user.id, &user.identity_id, &user.email, &roles)?;

        let mut permissions = self
            .read_repo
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

    pub async fn update_profile(&self, cmd: UpdateUserProfileCommand) -> OrbitResult<()> {
        let mut v = Validator::new();
        v.not_nil_uuid(cmd.user_id, "UserId");
        v.not_empty(&cmd.first_name, "FirstName");
        v.max_len(&cmd.first_name, 100, "FirstName");
        v.not_empty(&cmd.last_name, "LastName");
        v.max_len(&cmd.last_name, 100, "LastName");
        v.finish()?;

        let Some(mut user) = self.repo.get_by_id(cmd.user_id).await? else {
            return Err(UserErrors::not_found(cmd.user_id));
        };
        user.update_profile(&cmd.first_name, &cmd.last_name, self.clock.utc_now())?;
        let events = user.take_domain_events();
        self.repo.update(&user, &events).await
    }

    pub async fn change_role(&self, cmd: ChangeUserRoleCommand) -> OrbitResult<()> {
        let mut v = Validator::new();
        v.not_nil_uuid(cmd.user_id, "UserId");
        v.not_empty(&cmd.role_name, "RoleName");
        v.max_len(&cmd.role_name, 50, "RoleName");
        v.finish()?;

        let Some(role) = Role::from_name(cmd.role_name.trim()) else {
            return Err(UserErrors::invalid_role(&cmd.role_name));
        };
        let Some(mut user) = self.repo.get_by_id(cmd.user_id).await? else {
            return Err(UserErrors::not_found(cmd.user_id));
        };

        user.set_single_role(role);
        let events = user.take_domain_events();
        self.repo.update(&user, &events).await?;
        self.cache
            .remove(&format!("auth:permissions:{}", user.identity_id))
            .await;
        Ok(())
    }

    pub async fn get_user(&self, user_id: Uuid) -> OrbitResult<UserResponse> {
        self.read_repo
            .get_user_by_id(user_id)
            .await?
            .ok_or_else(|| UserErrors::not_found(user_id))
    }

    pub async fn get_users(&self) -> OrbitResult<Vec<UserResponse>> {
        self.read_repo.get_all_users().await
    }

    pub async fn get_user_permissions(&self, identity_id: &str) -> OrbitResult<PermissionsResponse> {
        self.read_repo
            .get_permissions_by_identity_id(identity_id)
            .await?
            .ok_or_else(|| {
                orbit_common_domain::AppError::not_found(
                    "Users.IdentityNotFound",
                    format!("Active user with identity '{identity_id}' was not found."),
                )
            })
    }

    pub async fn on_user_registered_domain_event(
        &self,
        event_id: Uuid,
        occurred_on_utc: DateTime<Utc>,
        ev: UserRegisteredDomainEvent,
    ) -> OrbitResult<()> {
        let user = self.get_user(ev.user_id).await?;
        publish_integration_event(
            self.event_bus.as_ref(),
            &UserRegisteredIntegrationEvent {
                id: event_id,
                occurred_on_utc,
                user_id: user.id,
                email: user.email,
                first_name: user.first_name,
                last_name: user.last_name,
            },
        )
        .await
    }

    pub async fn on_user_profile_updated_domain_event(
        &self,
        event_id: Uuid,
        occurred_on_utc: DateTime<Utc>,
        ev: UserProfileUpdatedDomainEvent,
    ) -> OrbitResult<()> {
        publish_integration_event(
            self.event_bus.as_ref(),
            &UserProfileUpdatedIntegrationEvent {
                id: event_id,
                occurred_on_utc,
                user_id: ev.user_id,
                first_name: ev.first_name,
                last_name: ev.last_name,
            },
        )
        .await
    }
}
