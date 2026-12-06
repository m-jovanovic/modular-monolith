//! Users module root: module state, HTTP routes, event subscriptions and outbox wiring.
//! The API crate may only use this root and `contracts`.

pub mod contracts;
pub mod database;
pub mod domain;
pub mod features;
mod seed;

use features::permission_service::UsersPermissionService;

pub use seed::DemoUser;

use crate::users::domain::UserProfileUpdatedDomainEvent;
use crate::users::domain::UserRegisteredDomainEvent;
use async_trait::async_trait;
use axum::routing::get;
use axum::routing::post;
use axum::routing::put;
use axum::Router;
use chrono::DateTime;
use chrono::Utc;
use database::UsersDb;
use database::MESSAGING_SQL;
use features::change_user_role::change_role;
use features::get_user::get_current_user;
use features::get_users::get_users;
use features::login_user::login_user;
use features::register_user::register_user;
use features::register_user::UserRegisteredDomainEventHandler;
use features::update_user_profile::update_profile;
use features::update_user_profile::UserProfileUpdatedDomainEventHandler;
use modular_monolith_common_application::CacheService;
use modular_monolith_common_application::DateTimeProvider;
use modular_monolith_common_application::EventBus;
use modular_monolith_common_application::PermissionService;
use modular_monolith_common_application::SpanSink;
use modular_monolith_common_domain::AppError;
use modular_monolith_common_domain::AppResult;
use modular_monolith_common_infrastructure::spawn_module_outbox_processor;
use modular_monolith_common_infrastructure::AuthConfig;
use modular_monolith_common_infrastructure::ModuleOutboxDispatcher;
use modular_monolith_common_infrastructure::OutboxActivityTracker;
use modular_monolith_common_infrastructure::OutboxWakeupSignal;
use modular_monolith_common_infrastructure::RegisteredModuleSchema;
use sqlx::PgPool;
use std::sync::Arc;
use tokio::task::JoinHandle;
use uuid::Uuid;

/// Everything the users handlers need, shared by endpoints, inbox consumers and the outbox.
pub struct UsersModule {
    pub db: UsersDb,
    pub pool: PgPool,
    pub clock: Arc<dyn DateTimeProvider>,
    pub event_bus: Arc<dyn EventBus>,
    pub auth_config: AuthConfig,
    pub cache: Arc<dyn CacheService>,
    span_sink: Option<Arc<dyn SpanSink>>,
}

impl UsersModule {
    pub fn new(
        pool: PgPool,
        auth_config: AuthConfig,
        cache: Arc<dyn CacheService>,
        clock: Arc<dyn DateTimeProvider>,
        event_bus: Arc<dyn EventBus>,
        span_sink: Option<Arc<dyn SpanSink>>,
    ) -> Arc<Self> {
        Arc::new(Self {
            db: UsersDb {
                pool: pool.clone(),
                wakeup: OutboxWakeupSignal::new(),
            },
            pool,
            clock,
            event_bus,
            auth_config,
            cache,
            span_sink,
        })
    }

    pub fn is_oidc_mode(&self) -> bool {
        self.auth_config.is_oidc_mode()
    }

    /// The permission lookup the shared auth middleware uses (`Common -> Users` seam).
    pub fn permission_service(self: &Arc<Self>) -> Arc<dyn PermissionService> {
        Arc::new(UsersPermissionService(Arc::clone(self)))
    }

    pub fn router(self: &Arc<Self>) -> Router {
        Router::new()
            .route("/api/users/register", post(register_user))
            .route("/api/users/login", post(login_user))
            .route("/api/users/me", get(get_current_user))
            .route("/api/users", get(get_users))
            .route("/api/users/me/profile", put(update_profile))
            .route("/api/users/{id}/role", put(change_role))
            .with_state(Arc::clone(self))
    }

    pub fn start_outbox(
        self: &Arc<Self>,
        outbox_tracker: Arc<OutboxActivityTracker>,
    ) -> JoinHandle<()> {
        spawn_module_outbox_processor(
            self.pool.clone(),
            MESSAGING_SQL,
            self.db.wakeup.clone(),
            outbox_tracker,
            Arc::new(OutboxDispatcher(Arc::clone(self))),
            self.span_sink.clone(),
        )
    }

    pub fn schema_descriptor() -> RegisteredModuleSchema {
        RegisteredModuleSchema {
            module_name: "Users".into(),
            schema_name: "users".into(),
            db_context: "UsersDbContext".into(),
        }
    }
}

struct OutboxDispatcher(Arc<UsersModule>);

#[async_trait]
impl ModuleOutboxDispatcher for OutboxDispatcher {
    fn handlers_for(&self, event_type: &str) -> Vec<&'static str> {
        match event_type {
            UserRegisteredDomainEvent::EVENT_TYPE => vec!["UserRegisteredDomainEventHandler"],
            UserProfileUpdatedDomainEvent::EVENT_TYPE => {
                vec!["UserProfileUpdatedDomainEventHandler"]
            }
            _ => Vec::new(),
        }
    }

    async fn dispatch(
        &self,
        handler_name: &str,
        event_id: Uuid,
        _event_type: &str,
        occurred_on_utc: DateTime<Utc>,
        content: &serde_json::Value,
    ) -> AppResult<()> {
        match handler_name {
            "UserRegisteredDomainEventHandler" => {
                let ev: UserRegisteredDomainEvent = serde_json::from_value(content.clone())
                    .map_err(|e| AppError::failure("Outbox.Deserialize", e.to_string()))?;
                UserRegisteredDomainEventHandler::handle(
                    &self.0.pool,
                    self.0.event_bus.as_ref(),
                    event_id,
                    occurred_on_utc,
                    ev,
                )
                .await
            }
            "UserProfileUpdatedDomainEventHandler" => {
                let ev: UserProfileUpdatedDomainEvent = serde_json::from_value(content.clone())
                    .map_err(|e| AppError::failure("Outbox.Deserialize", e.to_string()))?;
                UserProfileUpdatedDomainEventHandler::handle(
                    self.0.event_bus.as_ref(),
                    event_id,
                    occurred_on_utc,
                    ev,
                )
                .await
            }
            _ => Ok(()),
        }
    }
}

pub use database::migrate_users_schema;
