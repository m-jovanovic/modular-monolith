pub mod database;
mod outbox;
mod public_api;
mod repositories;

use std::sync::Arc;

use orbit_catalog_application::CatalogModuleApi;
use orbit_catalog_public_api::CatalogPublicApi;
use orbit_common_application::{DateTimeProvider, EventBus, SpanSink};
use orbit_common_infrastructure::{
    spawn_module_outbox_processor, OutboxActivityTracker, OutboxWakeupSignal,
    RegisteredModuleSchema,
};
use sqlx::PgPool;
use tokio::task::JoinHandle;

use database::MESSAGING_SQL;
use outbox::CatalogOutboxDispatcher;
use public_api::PgCatalogPublicApi;
use repositories::{PgCatalogReadRepository, PgCatalogRepository};

pub use database::migrate_catalog_schema;

pub struct CatalogModuleRuntime {
    pub api: Arc<CatalogModuleApi>,
    pub public_api: Arc<dyn CatalogPublicApi>,
    pub schema_descriptor: RegisteredModuleSchema,
    pub outbox_handle: JoinHandle<()>,
}

pub fn build_catalog_module(
    pool: PgPool,
    clock: Arc<dyn DateTimeProvider>,
    event_bus: Arc<dyn EventBus>,
    outbox_tracker: Arc<OutboxActivityTracker>,
    span_sink: Option<Arc<dyn SpanSink>>,
) -> CatalogModuleRuntime {
    let wakeup = OutboxWakeupSignal::new();
    let repo = Arc::new(PgCatalogRepository {
        pool: pool.clone(),
        wakeup: wakeup.clone(),
    });
    let read_repo = Arc::new(PgCatalogReadRepository { pool: pool.clone() });
    let public_api: Arc<dyn CatalogPublicApi> = Arc::new(PgCatalogPublicApi { pool: pool.clone() });

    let api = Arc::new(CatalogModuleApi::new(repo, read_repo, clock, event_bus));
    let dispatcher = Arc::new(CatalogOutboxDispatcher {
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

    CatalogModuleRuntime {
        api,
        public_api,
        schema_descriptor: RegisteredModuleSchema {
            module_name: "Catalog".into(),
            schema_name: "catalog".into(),
            db_context: "CatalogDbContext".into(),
        },
        outbox_handle,
    }
}
