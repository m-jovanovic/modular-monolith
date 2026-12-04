pub mod database;
mod inbox;
mod outbox;
mod repositories;

use std::sync::Arc;

use orbit_common_application::{DateTimeProvider, EventBus, SpanSink};
use orbit_common_event_bus::SubscriptionRegistrar;
use orbit_common_infrastructure::{
    spawn_module_outbox_processor, IdempotentInboxHandler, OutboxActivityTracker,
    OutboxWakeupSignal, RegisteredModuleSchema,
};
use orbit_inventory_integration_events::OrderStockReservedIntegrationEvent;
use orbit_orders_integration_events::OrderCancelledIntegrationEvent;
use orbit_shipments_application::ShipmentsModuleApi;
use sqlx::PgPool;
use tokio::task::JoinHandle;

use database::MESSAGING_SQL;
use inbox::{OrderCancelledShipmentsConsumer, OrderStockReservedShipmentsConsumer};
use outbox::ShipmentsOutboxDispatcher;
use repositories::{PgShipmentsReadRepository, PgShipmentsRepository};

pub use database::migrate_shipments_schema;

pub struct ShipmentsModuleRuntime {
    pub api: Arc<ShipmentsModuleApi>,
    pub schema_descriptor: RegisteredModuleSchema,
    pub outbox_handle: JoinHandle<()>,
}

pub struct ShipmentsModuleBuilder {
    pool: PgPool,
    wakeup: OutboxWakeupSignal,
    pub api: Arc<ShipmentsModuleApi>,
    span_sink: Option<Arc<dyn SpanSink>>,
}

impl ShipmentsModuleBuilder {
    pub fn new(
        pool: PgPool,
        clock: Arc<dyn DateTimeProvider>,
        event_bus: Arc<dyn EventBus>,
        span_sink: Option<Arc<dyn SpanSink>>,
    ) -> Self {
        let wakeup = OutboxWakeupSignal::new();
        let repo = Arc::new(PgShipmentsRepository {
            pool: pool.clone(),
            wakeup: wakeup.clone(),
        });
        let read_repo = Arc::new(PgShipmentsReadRepository { pool: pool.clone() });
        let api = Arc::new(ShipmentsModuleApi::new(repo, read_repo, clock, event_bus));
        Self {
            pool,
            wakeup,
            api,
            span_sink,
        }
    }

    pub fn register_subscriptions(&self, registrar: &mut SubscriptionRegistrar) {
        registrar.subscribe::<OrderStockReservedIntegrationEvent, _>(
            "shipments.order-stock-reserved",
            "IdempotentOrderStockReservedIntegrationEventHandler",
            IdempotentInboxHandler::new(
                self.pool.clone(),
                MESSAGING_SQL,
                self.wakeup.clone(),
                "Shipments.OrderStockReservedIntegrationEventHandler",
                Arc::new(OrderStockReservedShipmentsConsumer {
                    api: Arc::clone(&self.api),
                }),
                self.span_sink.clone(),
            ),
        );
        registrar.subscribe::<OrderCancelledIntegrationEvent, _>(
            "shipments.order-cancelled",
            "IdempotentOrderCancelledIntegrationEventHandler",
            IdempotentInboxHandler::new(
                self.pool.clone(),
                MESSAGING_SQL,
                self.wakeup.clone(),
                "Shipments.OrderCancelledIntegrationEventHandler",
                Arc::new(OrderCancelledShipmentsConsumer {
                    api: Arc::clone(&self.api),
                }),
                self.span_sink.clone(),
            ),
        );
    }

    pub fn start_outbox(self, outbox_tracker: Arc<OutboxActivityTracker>) -> ShipmentsModuleRuntime {
        let dispatcher = Arc::new(ShipmentsOutboxDispatcher {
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
        ShipmentsModuleRuntime {
            api: self.api,
            schema_descriptor: RegisteredModuleSchema {
                module_name: "Shipments".into(),
                schema_name: "shipments".into(),
                db_context: "ShipmentsDbContext".into(),
            },
            outbox_handle,
        }
    }
}
