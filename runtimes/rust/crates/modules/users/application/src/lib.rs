pub mod abstractions;
pub mod authentication;
pub mod module_api;
pub mod users;

pub use abstractions::{JwtTokenProvider, PasswordHasher, UsersReadRepository, UsersRepository};
pub use authentication::login_user::{AuthTokenResponse, LoginUserCommand, LoginUserHandler};
pub use authentication::provision_external_user::{
    ProvisionExternalUserCommand, ProvisionExternalUserHandler,
};
pub use authentication::register_user::{
    RegisterUserCommand, RegisterUserHandler, UserRegisteredDomainEventHandler,
};
pub use module_api::UsersModuleApi;
pub use users::change_user_role::{ChangeUserRoleCommand, ChangeUserRoleHandler};
pub use users::get_user::{GetUserHandler, UserResponse};
pub use users::get_user_permissions::GetUserPermissionsHandler;
pub use users::get_users::GetUsersHandler;
pub use users::update_user_profile::{
    UpdateUserProfileCommand, UpdateUserProfileHandler, UserProfileUpdatedDomainEventHandler,
};
