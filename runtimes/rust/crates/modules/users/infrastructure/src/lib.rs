mod authentication;
mod authorization;
pub mod database;
mod outbox;
mod users;

use std::sync::Arc;

use orbit_common_application::{
    CacheService, DateTimeProvider, EventBus, PermissionService, SpanSink,
};
use orbit_common_infrastructure::{
    spawn_module_outbox_processor, AuthConfig, OutboxActivityTracker, OutboxWakeupSignal,
    RegisteredModuleSchema,
};
use orbit_users_application::UsersModuleApi;
use sqlx::PgPool;
use tokio::task::JoinHandle;

use authentication::{Argon2idPasswordHasher, Hs512JwtTokenProvider};
use authorization::UsersPermissionService;
use database::MESSAGING_SQL;
use outbox::UsersOutboxDispatcher;
use users::{PgUsersReadRepository, PgUsersRepository};

pub use database::migrate_users_schema;

pub struct UsersModuleRuntime {
    pub api: Arc<UsersModuleApi>,
    pub permission_service: Arc<dyn PermissionService>,
    pub schema_descriptor: RegisteredModuleSchema,
    pub outbox_handle: JoinHandle<()>,
}

pub fn build_users_module(
    pool: PgPool,
    auth_config: AuthConfig,
    cache: Arc<dyn CacheService>,
    clock: Arc<dyn DateTimeProvider>,
    event_bus: Arc<dyn EventBus>,
    outbox_tracker: Arc<OutboxActivityTracker>,
    span_sink: Option<Arc<dyn SpanSink>>,
) -> UsersModuleRuntime {
    let wakeup = OutboxWakeupSignal::new();
    let is_oidc = auth_config.is_oidc_mode();
    let repo = Arc::new(PgUsersRepository {
        pool: pool.clone(),
        wakeup: wakeup.clone(),
    });
    let read_repo = Arc::new(PgUsersReadRepository { pool: pool.clone() });
    let hasher = Arc::new(Argon2idPasswordHasher);
    let jwt_provider = Arc::new(Hs512JwtTokenProvider {
        config: auth_config,
    });

    let api = Arc::new(UsersModuleApi::new(
        repo,
        read_repo,
        hasher,
        jwt_provider,
        cache,
        clock,
        event_bus,
        is_oidc,
    ));

    let permission_service: Arc<dyn PermissionService> = Arc::new(UsersPermissionService {
        api: Arc::clone(&api),
    });

    let dispatcher = Arc::new(UsersOutboxDispatcher {
        api: Arc::clone(&api),
    });
    let outbox_handle = spawn_module_outbox_processor(
        pool,
        MESSAGING_SQL,
        wakeup,
        outbox_tracker,
        dispatcher,
        span_sink,
    );

    UsersModuleRuntime {
        api,
        permission_service,
        schema_descriptor: RegisteredModuleSchema {
            module_name: "Users".into(),
            schema_name: "users".into(),
            db_context: "UsersDbContext".into(),
        },
        outbox_handle,
    }
}
