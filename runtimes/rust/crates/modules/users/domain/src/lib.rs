use chrono::{DateTime, Utc};
use orbit_common_domain::{AppError, DomainEventEnvelope, OrbitResult};
use serde::{Deserialize, Serialize};
use uuid::Uuid;

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub enum Role {
    Admin,
    CatalogManager,
    WarehouseOperator,
    Customer,
}

impl Role {
    pub fn as_str(&self) -> &'static str {
        match self {
            Self::Admin => "Admin",
            Self::CatalogManager => "CatalogManager",
            Self::WarehouseOperator => "WarehouseOperator",
            Self::Customer => "Customer",
        }
    }

    pub fn from_name(raw: &str) -> Option<Self> {
        match raw {
            "Admin" => Some(Self::Admin),
            "CatalogManager" => Some(Self::CatalogManager),
            "WarehouseOperator" => Some(Self::WarehouseOperator),
            "Customer" => Some(Self::Customer),
            _ => None,
        }
    }
}

pub mod permissions {
    pub const GET_USER: &str = "users:read";
    pub const MODIFY_USER: &str = "users:modify";
    pub const READ_CATALOG: &str = "catalog:read";
    pub const MODIFY_CATALOG: &str = "catalog:modify";
    pub const READ_INVENTORY: &str = "inventory:read";
    pub const MODIFY_INVENTORY: &str = "inventory:modify";
    pub const READ_ORDERS: &str = "orders:read";
    pub const CREATE_ORDERS: &str = "orders:create";
    pub const MANAGE_ORDERS: &str = "orders:manage";
    pub const READ_SHIPMENTS: &str = "shipments:read";
    pub const MANAGE_SHIPMENTS: &str = "shipments:manage";
    pub const READ_SYSTEM: &str = "system:read";
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct UserRegisteredDomainEvent {
    pub user_id: Uuid,
}

impl UserRegisteredDomainEvent {
    pub const EVENT_TYPE: &'static str = "UserRegisteredDomainEvent";
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct UserProfileUpdatedDomainEvent {
    pub user_id: Uuid,
    pub first_name: String,
    pub last_name: String,
}

impl UserProfileUpdatedDomainEvent {
    pub const EVENT_TYPE: &'static str = "UserProfileUpdatedDomainEvent";
}

pub struct UserErrors;

impl UserErrors {
    pub fn not_found(user_id: Uuid) -> AppError {
        AppError::not_found(
            "Users.NotFound",
            format!("The user with identifier '{user_id}' was not found."),
        )
    }

    pub fn email_already_in_use() -> AppError {
        AppError::conflict(
            "Users.EmailAlreadyInUse",
            "The specified email address is already registered.",
        )
    }

    pub fn invalid_credentials() -> AppError {
        AppError::problem("Users.InvalidCredentials", "Invalid email or password.")
    }

    pub fn deactivated() -> AppError {
        AppError::problem(
            "Users.Deactivated",
            "This user account has been deactivated.",
        )
    }

    pub fn invalid_role(role_name: &str) -> AppError {
        AppError::problem(
            "Users.InvalidRole",
            format!("The role '{role_name}' is not recognized."),
        )
    }

    pub fn local_auth_disabled_register() -> AppError {
        AppError::problem(
            "Users.LocalAuthDisabled",
            "Local password registration is disabled when Authentication:Mode is set to 'Oidc'. Authenticate via your configured Identity Provider.",
        )
    }

    pub fn local_auth_disabled_login() -> AppError {
        AppError::problem(
            "Users.LocalAuthDisabled",
            "Local password login is disabled when Authentication:Mode is set to 'Oidc'. Obtain a bearer token from your configured Identity Provider.",
        )
    }
}

#[derive(Debug, Clone)]
pub struct User {
    pub id: Uuid,
    pub email: String,
    pub first_name: String,
    pub last_name: String,
    pub password_hash: Option<String>,
    pub identity_id: String,
    pub is_active: bool,
    pub created_at_utc: DateTime<Utc>,
    pub roles: Vec<Role>,
    domain_events: Vec<DomainEventEnvelope>,
}

impl User {
    pub fn create(
        email: &str,
        first_name: &str,
        last_name: &str,
        password_hash: String,
        initial_role: Role,
        created_at_utc: DateTime<Utc>,
    ) -> OrbitResult<Self> {
        if email.trim().is_empty() {
            return Err(AppError::problem("Users.InvalidEmail", "Email is required."));
        }
        let id = Uuid::new_v4();
        let mut user = Self {
            id,
            email: email.trim().to_ascii_lowercase(),
            first_name: first_name.trim().to_string(),
            last_name: last_name.trim().to_string(),
            password_hash: Some(password_hash),
            identity_id: id.to_string(),
            is_active: true,
            created_at_utc,
            roles: vec![initial_role],
            domain_events: Vec::new(),
        };
        user.domain_events.push(DomainEventEnvelope::new(
            UserRegisteredDomainEvent::EVENT_TYPE,
            created_at_utc,
            &UserRegisteredDomainEvent { user_id: id },
        ));
        Ok(user)
    }

    pub fn create_from_external_identity(
        identity_id: &str,
        email: &str,
        first_name: &str,
        last_name: &str,
        initial_role: Role,
        created_at_utc: DateTime<Utc>,
    ) -> OrbitResult<Self> {
        if identity_id.trim().is_empty() {
            return Err(AppError::problem(
                "Users.InvalidIdentityId",
                "External identity subject is required.",
            ));
        }
        if email.trim().is_empty() {
            return Err(AppError::problem("Users.InvalidEmail", "Email is required."));
        }
        let id = Uuid::new_v4();
        let mut user = Self {
            id,
            email: email.trim().to_ascii_lowercase(),
            first_name: first_name.trim().to_string(),
            last_name: last_name.trim().to_string(),
            password_hash: None,
            identity_id: identity_id.trim().to_string(),
            is_active: true,
            created_at_utc,
            roles: vec![initial_role],
            domain_events: Vec::new(),
        };
        user.domain_events.push(DomainEventEnvelope::new(
            UserRegisteredDomainEvent::EVENT_TYPE,
            created_at_utc,
            &UserRegisteredDomainEvent { user_id: id },
        ));
        Ok(user)
    }

    #[allow(clippy::too_many_arguments)]
    pub fn rehydrate(
        id: Uuid,
        email: String,
        first_name: String,
        last_name: String,
        password_hash: Option<String>,
        identity_id: String,
        is_active: bool,
        created_at_utc: DateTime<Utc>,
        roles: Vec<Role>,
    ) -> Self {
        Self {
            id,
            email,
            first_name,
            last_name,
            password_hash,
            identity_id,
            is_active,
            created_at_utc,
            roles,
            domain_events: Vec::new(),
        }
    }

    pub fn link_external_identity(&mut self, identity_id: &str) {
        if !identity_id.trim().is_empty() {
            self.identity_id = identity_id.trim().to_string();
        }
    }

    pub fn update_profile(
        &mut self,
        first_name: &str,
        last_name: &str,
        occurred_on_utc: DateTime<Utc>,
    ) -> OrbitResult<()> {
        let trimmed_first = first_name.trim();
        let trimmed_last = last_name.trim();
        if self.first_name == trimmed_first && self.last_name == trimmed_last {
            return Ok(());
        }
        self.first_name = trimmed_first.to_string();
        self.last_name = trimmed_last.to_string();
        self.domain_events.push(DomainEventEnvelope::new(
            UserProfileUpdatedDomainEvent::EVENT_TYPE,
            occurred_on_utc,
            &UserProfileUpdatedDomainEvent {
                user_id: self.id,
                first_name: self.first_name.clone(),
                last_name: self.last_name.clone(),
            },
        ));
        Ok(())
    }

    pub fn set_single_role(&mut self, role: Role) {
        self.roles.clear();
        self.roles.push(role);
    }

    pub fn take_domain_events(&mut self) -> Vec<DomainEventEnvelope> {
        std::mem::take(&mut self.domain_events)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn user_creation_normalizes_email_and_emits_registered_event() {
        let now = Utc::now();
        let mut user = User::create(
            "  Admin@Orbit.IO ",
            " Elena ",
            " Vance ",
            "HASH-SALT".into(),
            Role::Admin,
            now,
        )
        .expect("created");
        assert_eq!(user.email, "admin@orbit.io");
        assert_eq!(user.first_name, "Elena");
        assert_eq!(user.take_domain_events().len(), 1);
    }

    #[test]
    fn profile_update_is_idempotent_when_unchanged() {
        let now = Utc::now();
        let mut user = User::create("a@b.io", "Liam", "O'Connor", "H".into(), Role::Customer, now)
            .expect("created");
        let _ = user.take_domain_events();

        user.update_profile("Liam", "O'Connor", now).expect("noop");
        assert!(user.take_domain_events().is_empty());

        user.update_profile("Liam", "Vance", now).expect("changed");
        assert_eq!(user.take_domain_events().len(), 1);
    }

    #[test]
    fn roles_external_identity_and_user_errors_cover_all_branches() {
        let now = Utc::now();
        for (role, name) in [
            (Role::Admin, "Admin"),
            (Role::CatalogManager, "CatalogManager"),
            (Role::WarehouseOperator, "WarehouseOperator"),
            (Role::Customer, "Customer"),
        ] {
            assert_eq!(role.as_str(), name);
            assert_eq!(Role::from_name(name), Some(role));
        }
        assert_eq!(Role::from_name("UnknownRole"), None);

        assert!(User::create("  ", "A", "B", "H".into(), Role::Customer, now).is_err());
        assert!(User::create_from_external_identity(" ", "a@b.io", "A", "B", Role::Customer, now).is_err());
        assert!(User::create_from_external_identity("sub-1", " ", "A", "B", Role::Customer, now).is_err());

        let mut ext = User::create_from_external_identity(
            " auth0|123 ",
            " Ext@Orbit.io ",
            " Ada ",
            " Lovelace ",
            Role::Customer,
            now,
        )
        .expect("external user created");
        assert_eq!(ext.identity_id, "auth0|123");
        assert_eq!(ext.email, "ext@orbit.io");
        assert!(ext.password_hash.is_none());
        assert_eq!(ext.take_domain_events().len(), 1);

        ext.link_external_identity("   ");
        assert_eq!(ext.identity_id, "auth0|123");
        ext.link_external_identity(" okta|456 ");
        assert_eq!(ext.identity_id, "okta|456");

        ext.set_single_role(Role::WarehouseOperator);
        assert_eq!(ext.roles, vec![Role::WarehouseOperator]);

        let rehydrated = User::rehydrate(
            ext.id,
            ext.email.clone(),
            ext.first_name.clone(),
            ext.last_name.clone(),
            None,
            ext.identity_id.clone(),
            false,
            now,
            vec![Role::Customer],
        );
        assert!(!rehydrated.is_active);

        let _ = UserErrors::not_found(Uuid::new_v4());
        let _ = UserErrors::email_already_in_use();
        let _ = UserErrors::invalid_credentials();
        let _ = UserErrors::deactivated();
        let _ = UserErrors::invalid_role("Bogus");
        let _ = UserErrors::local_auth_disabled_register();
        let _ = UserErrors::local_auth_disabled_login();
    }
}
