//! Catalog module root: module state, HTTP routes, event subscriptions and outbox wiring.
//! The API crate may only use this root and `contracts`.

pub mod contracts;
pub mod database;
pub mod domain;
pub mod features;

use features::catalog_public_api::CatalogPublicApiImpl;
use features::create_category::create_category;
use features::create_product::create_product;
use features::discontinue_product::discontinue_product;
use features::get_categories::get_categories;
use features::get_product_by_id::get_product_by_id;
use features::publish_product::publish_product;
use features::search_products::search_products;
use features::update_product_details::update_product_details;
use features::update_product_price::update_product_price;

use crate::catalog::contracts::CatalogPublicApi;
use crate::catalog::domain::ProductDiscontinuedDomainEvent;
use crate::catalog::domain::ProductPriceUpdatedDomainEvent;
use crate::catalog::domain::ProductPublishedDomainEvent;
use async_trait::async_trait;
use axum::routing::{get, post, put};
use axum::Router;
use chrono::DateTime;
use chrono::Utc;
use database::CatalogDb;
use database::MESSAGING_SQL;
use features::discontinue_product::ProductDiscontinuedDomainEventHandler;
use features::publish_product::ProductPublishedDomainEventHandler;
use features::update_product_price::ProductPriceUpdatedDomainEventHandler;
use modular_monolith_common_application::DateTimeProvider;
use modular_monolith_common_application::EventBus;
use modular_monolith_common_application::SpanSink;
use modular_monolith_common_domain::AppError;
use modular_monolith_common_domain::AppResult;
use modular_monolith_common_infrastructure::spawn_module_outbox_processor;
use modular_monolith_common_infrastructure::ModuleOutboxDispatcher;
use modular_monolith_common_infrastructure::OutboxActivityTracker;
use modular_monolith_common_infrastructure::OutboxWakeupSignal;
use modular_monolith_common_infrastructure::RegisteredModuleSchema;
use sqlx::PgPool;
use std::sync::Arc;
use tokio::task::JoinHandle;
use uuid::Uuid;

/// Everything the catalog handlers need, shared by endpoints, inbox consumers and the outbox.
pub struct CatalogModule {
    pub db: CatalogDb,
    pub pool: PgPool,
    pub clock: Arc<dyn DateTimeProvider>,
    pub event_bus: Arc<dyn EventBus>,
    /// The synchronous read-only contract other modules (Orders) use for product snapshots.
    pub public_api: Arc<dyn CatalogPublicApi>,
    span_sink: Option<Arc<dyn SpanSink>>,
}

impl CatalogModule {
    pub fn new(
        pool: PgPool,
        clock: Arc<dyn DateTimeProvider>,
        event_bus: Arc<dyn EventBus>,
        span_sink: Option<Arc<dyn SpanSink>>,
    ) -> Arc<Self> {
        Arc::new(Self {
            public_api: Arc::new(CatalogPublicApiImpl { pool: pool.clone() }),
            db: CatalogDb {
                pool: pool.clone(),
                wakeup: OutboxWakeupSignal::new(),
            },
            pool,
            clock,
            event_bus,
            span_sink,
        })
    }

    pub fn router(self: &Arc<Self>) -> Router {
        Router::new()
            .route(
                "/api/catalog/categories",
                get(get_categories).post(create_category),
            )
            .route(
                "/api/catalog/products",
                get(search_products).post(create_product),
            )
            .route(
                "/api/catalog/products/{id}",
                get(get_product_by_id).put(update_product_details),
            )
            .route("/api/catalog/products/{id}/publish", post(publish_product))
            .route(
                "/api/catalog/products/{id}/price",
                put(update_product_price),
            )
            .route(
                "/api/catalog/products/{id}/discontinue",
                post(discontinue_product),
            )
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
            module_name: "Catalog".into(),
            schema_name: "catalog".into(),
            db_context: "CatalogDbContext".into(),
        }
    }
}

struct OutboxDispatcher(Arc<CatalogModule>);

#[async_trait]
impl ModuleOutboxDispatcher for OutboxDispatcher {
    fn handlers_for(&self, event_type: &str) -> Vec<&'static str> {
        match event_type {
            ProductPublishedDomainEvent::EVENT_TYPE => vec!["ProductPublishedDomainEventHandler"],
            ProductPriceUpdatedDomainEvent::EVENT_TYPE => {
                vec!["ProductPriceUpdatedDomainEventHandler"]
            }
            ProductDiscontinuedDomainEvent::EVENT_TYPE => {
                vec!["ProductDiscontinuedDomainEventHandler"]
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
            "ProductPublishedDomainEventHandler" => {
                let ev: ProductPublishedDomainEvent = serde_json::from_value(content.clone())
                    .map_err(|e| AppError::failure("Outbox.Deserialize", e.to_string()))?;
                ProductPublishedDomainEventHandler::handle(
                    self.0.event_bus.as_ref(),
                    event_id,
                    occurred_on_utc,
                    ev,
                )
                .await
            }
            "ProductPriceUpdatedDomainEventHandler" => {
                let ev: ProductPriceUpdatedDomainEvent = serde_json::from_value(content.clone())
                    .map_err(|e| AppError::failure("Outbox.Deserialize", e.to_string()))?;
                ProductPriceUpdatedDomainEventHandler::handle(
                    self.0.event_bus.as_ref(),
                    event_id,
                    occurred_on_utc,
                    ev,
                )
                .await
            }
            "ProductDiscontinuedDomainEventHandler" => {
                let ev: ProductDiscontinuedDomainEvent = serde_json::from_value(content.clone())
                    .map_err(|e| AppError::failure("Outbox.Deserialize", e.to_string()))?;
                ProductDiscontinuedDomainEventHandler::handle(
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

pub use database::migrate_catalog_schema;
mod seed;
