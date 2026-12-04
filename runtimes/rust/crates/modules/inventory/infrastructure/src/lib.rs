pub mod database;
mod inbox;
mod outbox;
mod repositories;

use std::sync::Arc;

use orbit_catalog_integration_events::{
    ProductDiscontinuedIntegrationEvent, ProductPublishedIntegrationEvent,
};
use orbit_common_application::{DateTimeProvider, EventBus, SpanSink};
use orbit_common_event_bus::SubscriptionRegistrar;
use orbit_common_infrastructure::{
    spawn_module_outbox_processor, IdempotentInboxHandler, OutboxActivityTracker,
    OutboxWakeupSignal, RegisteredModuleSchema,
};
use orbit_inventory_application::InventoryModuleApi;
use orbit_orders_integration_events::{OrderCancelledIntegrationEvent, OrderPlacedIntegrationEvent};
use orbit_shipments_integration_events::ShipmentDispatchedIntegrationEvent;
use sqlx::PgPool;
use tokio::task::JoinHandle;

use database::MESSAGING_SQL;
use inbox::{
    OrderCancelledConsumer, OrderPlacedConsumer, ProductDiscontinuedConsumer,
    ProductPublishedConsumer, ShipmentDispatchedConsumer,
};
use outbox::InventoryOutboxDispatcher;
use repositories::{PgInventoryReadRepository, PgInventoryRepository};

pub use database::migrate_inventory_schema;

pub struct InventoryModuleRuntime {
    pub api: Arc<InventoryModuleApi>,
    pub schema_descriptor: RegisteredModuleSchema,
    pub outbox_handle: JoinHandle<()>,
}

pub struct InventoryModuleBuilder {
    pool: PgPool,
    wakeup: OutboxWakeupSignal,
    pub api: Arc<InventoryModuleApi>,
    span_sink: Option<Arc<dyn SpanSink>>,
}

impl InventoryModuleBuilder {
    pub fn new(
        pool: PgPool,
        clock: Arc<dyn DateTimeProvider>,
        event_bus: Arc<dyn EventBus>,
        span_sink: Option<Arc<dyn SpanSink>>,
    ) -> Self {
        let wakeup = OutboxWakeupSignal::new();
        let repo = Arc::new(PgInventoryRepository {
            pool: pool.clone(),
            wakeup: wakeup.clone(),
        });
        let read_repo = Arc::new(PgInventoryReadRepository { pool: pool.clone() });
        let api = Arc::new(InventoryModuleApi::new(repo, read_repo, clock, event_bus));
        Self {
            pool,
            wakeup,
            api,
            span_sink,
        }
    }

    pub fn register_subscriptions(&self, registrar: &mut SubscriptionRegistrar) {
        registrar.subscribe::<ProductPublishedIntegrationEvent, _>(
            "inventory.product-published",
            "IdempotentProductPublishedIntegrationEventHandler",
            IdempotentInboxHandler::new(
                self.pool.clone(),
                MESSAGING_SQL,
                self.wakeup.clone(),
                "Inventory.ProductPublishedIntegrationEventHandler",
                Arc::new(ProductPublishedConsumer {
                    api: Arc::clone(&self.api),
                }),
                self.span_sink.clone(),
            ),
        );
        registrar.subscribe::<ProductDiscontinuedIntegrationEvent, _>(
            "inventory.product-discontinued",
            "IdempotentProductDiscontinuedIntegrationEventHandler",
            IdempotentInboxHandler::new(
                self.pool.clone(),
                MESSAGING_SQL,
                self.wakeup.clone(),
                "Inventory.ProductDiscontinuedIntegrationEventHandler",
                Arc::new(ProductDiscontinuedConsumer {
                    api: Arc::clone(&self.api),
                }),
                self.span_sink.clone(),
            ),
        );
        registrar.subscribe::<OrderPlacedIntegrationEvent, _>(
            "inventory.order-placed",
            "IdempotentOrderPlacedIntegrationEventHandler",
            IdempotentInboxHandler::new(
                self.pool.clone(),
                MESSAGING_SQL,
                self.wakeup.clone(),
                "Inventory.OrderPlacedIntegrationEventHandler",
                Arc::new(OrderPlacedConsumer {
                    api: Arc::clone(&self.api),
                }),
                self.span_sink.clone(),
            ),
        );
        registrar.subscribe::<OrderCancelledIntegrationEvent, _>(
            "inventory.order-cancelled",
            "IdempotentOrderCancelledIntegrationEventHandler",
            IdempotentInboxHandler::new(
                self.pool.clone(),
                MESSAGING_SQL,
                self.wakeup.clone(),
                "Inventory.OrderCancelledIntegrationEventHandler",
                Arc::new(OrderCancelledConsumer {
                    api: Arc::clone(&self.api),
                }),
                self.span_sink.clone(),
            ),
        );
        registrar.subscribe::<ShipmentDispatchedIntegrationEvent, _>(
            "inventory.shipment-dispatched",
            "IdempotentShipmentDispatchedIntegrationEventHandler",
            IdempotentInboxHandler::new(
                self.pool.clone(),
                MESSAGING_SQL,
                self.wakeup.clone(),
                "Inventory.ShipmentDispatchedIntegrationEventHandler",
                Arc::new(ShipmentDispatchedConsumer {
                    api: Arc::clone(&self.api),
                }),
                self.span_sink.clone(),
            ),
        );
    }

    pub fn start_outbox(self, outbox_tracker: Arc<OutboxActivityTracker>) -> InventoryModuleRuntime {
        let dispatcher = Arc::new(InventoryOutboxDispatcher {
            api: Arc::clone(&self.api),
        });
        let outbox_handle = spawn_module_outbox_processor(
            self.pool,
            MESSAGING_SQL,
            self.wakeup,
            outbox_tracker,
            dispatcher,
            self.span_sink,
        );
        InventoryModuleRuntime {
            api: self.api,
            schema_descriptor: RegisteredModuleSchema {
                module_name: "Inventory".into(),
                schema_name: "inventory".into(),
                db_context: "InventoryDbContext".into(),
            },
            outbox_handle,
        }
    }
}
