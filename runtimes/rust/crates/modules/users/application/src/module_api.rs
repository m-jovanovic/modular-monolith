use std::sync::Arc;

use chrono::{DateTime, Utc};
use orbit_common_application::{CacheService, DateTimeProvider, EventBus, PermissionsResponse};
use orbit_common_domain::OrbitResult;
use orbit_users_domain::{UserProfileUpdatedDomainEvent, UserRegisteredDomainEvent};
use uuid::Uuid;

use crate::abstractions::{
    JwtTokenProvider, PasswordHasher, UsersReadRepository, UsersRepository,
};
use crate::authentication::login_user::{AuthTokenResponse, LoginUserCommand, LoginUserHandler};
use crate::authentication::provision_external_user::{
    ProvisionExternalUserCommand, ProvisionExternalUserHandler,
};
use crate::authentication::register_user::{
    RegisterUserCommand, RegisterUserHandler, UserRegisteredDomainEventHandler,
};
use crate::users::change_user_role::{ChangeUserRoleCommand, ChangeUserRoleHandler};
use crate::users::get_user::{GetUserHandler, UserResponse};
use crate::users::get_user_permissions::GetUserPermissionsHandler;
use crate::users::get_users::GetUsersHandler;
use crate::users::update_user_profile::{
    UpdateUserProfileCommand, UpdateUserProfileHandler, UserProfileUpdatedDomainEventHandler,
};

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
        RegisterUserHandler::handle(
            self.repo.as_ref(),
            self.hasher.as_ref(),
            self.clock.as_ref(),
            cmd,
        )
        .await
    }

    pub async fn provision_external_user(
        &self,
        cmd: ProvisionExternalUserCommand,
    ) -> OrbitResult<Uuid> {
        ProvisionExternalUserHandler::handle(self.repo.as_ref(), self.clock.as_ref(), cmd).await
    }

    pub async fn login_user(&self, cmd: LoginUserCommand) -> OrbitResult<AuthTokenResponse> {
        LoginUserHandler::handle(
            self.repo.as_ref(),
            self.read_repo.as_ref(),
            self.hasher.as_ref(),
            self.jwt_provider.as_ref(),
            cmd,
        )
        .await
    }

    pub async fn update_profile(&self, cmd: UpdateUserProfileCommand) -> OrbitResult<()> {
        UpdateUserProfileHandler::handle(self.repo.as_ref(), self.clock.as_ref(), cmd).await
    }

    pub async fn change_role(&self, cmd: ChangeUserRoleCommand) -> OrbitResult<()> {
        ChangeUserRoleHandler::handle(self.repo.as_ref(), self.cache.as_ref(), cmd).await
    }

    pub async fn get_user(&self, user_id: Uuid) -> OrbitResult<UserResponse> {
        GetUserHandler::handle(self.read_repo.as_ref(), user_id).await
    }

    pub async fn get_users(&self) -> OrbitResult<Vec<UserResponse>> {
        GetUsersHandler::handle(self.read_repo.as_ref()).await
    }

    pub async fn get_user_permissions(&self, identity_id: &str) -> OrbitResult<PermissionsResponse> {
        GetUserPermissionsHandler::handle(self.read_repo.as_ref(), identity_id).await
    }

    pub async fn on_user_registered_domain_event(
        &self,
        event_id: Uuid,
        occurred_on_utc: DateTime<Utc>,
        ev: UserRegisteredDomainEvent,
    ) -> OrbitResult<()> {
        UserRegisteredDomainEventHandler::handle(
            self.read_repo.as_ref(),
            self.event_bus.as_ref(),
            event_id,
            occurred_on_utc,
            ev,
        )
        .await
    }

    pub async fn on_user_profile_updated_domain_event(
        &self,
        event_id: Uuid,
        occurred_on_utc: DateTime<Utc>,
        ev: UserProfileUpdatedDomainEvent,
    ) -> OrbitResult<()> {
        UserProfileUpdatedDomainEventHandler::handle(
            self.event_bus.as_ref(),
            event_id,
            occurred_on_utc,
            ev,
        )
        .await
    }
}
