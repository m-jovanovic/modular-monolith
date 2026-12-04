pub mod database;
mod inbox;
mod outbox;
mod repositories;

use std::sync::Arc;

use orbit_catalog_public_api::CatalogPublicApi;
use orbit_common_application::{DateTimeProvider, EventBus, SpanSink};
use orbit_common_event_bus::SubscriptionRegistrar;
use orbit_common_infrastructure::{
    spawn_module_outbox_processor, IdempotentInboxHandler, OutboxActivityTracker,
    OutboxWakeupSignal, RegisteredModuleSchema,
};
use orbit_inventory_integration_events::{
    OrderStockRejectedIntegrationEvent, OrderStockReservedIntegrationEvent,
};
use orbit_orders_application::OrdersModuleApi;
use orbit_shipments_integration_events::{
    ShipmentDeliveredIntegrationEvent, ShipmentDispatchedIntegrationEvent,
};
use orbit_users_integration_events::{
    UserProfileUpdatedIntegrationEvent, UserRegisteredIntegrationEvent,
};
use sqlx::PgPool;
use tokio::task::JoinHandle;

use database::MESSAGING_SQL;
use inbox::{
    OrderStockRejectedConsumer, OrderStockReservedConsumer, ShipmentDeliveredOrdersConsumer,
    ShipmentDispatchedOrdersConsumer, UserProfileUpdatedConsumer, UserRegisteredConsumer,
};
use outbox::OrdersOutboxDispatcher;
use repositories::{PgOrdersReadRepository, PgOrdersRepository};

pub use database::migrate_orders_schema;

pub struct OrdersModuleRuntime {
    pub api: Arc<OrdersModuleApi>,
    pub schema_descriptor: RegisteredModuleSchema,
    pub outbox_handle: JoinHandle<()>,
}

pub struct OrdersModuleBuilder {
    pool: PgPool,
    wakeup: OutboxWakeupSignal,
    pub api: Arc<OrdersModuleApi>,
    span_sink: Option<Arc<dyn SpanSink>>,
}

impl OrdersModuleBuilder {
    pub fn new(
        pool: PgPool,
        catalog_public_api: Arc<dyn CatalogPublicApi>,
        clock: Arc<dyn DateTimeProvider>,
        event_bus: Arc<dyn EventBus>,
        span_sink: Option<Arc<dyn SpanSink>>,
    ) -> Self {
        let wakeup = OutboxWakeupSignal::new();
        let repo = Arc::new(PgOrdersRepository {
            pool: pool.clone(),
            wakeup: wakeup.clone(),
        });
        let read_repo = Arc::new(PgOrdersReadRepository { pool: pool.clone() });
        let api = Arc::new(OrdersModuleApi::new(
            repo,
            read_repo,
            catalog_public_api,
            clock,
            event_bus,
        ));
        Self {
            pool,
            wakeup,
            api,
            span_sink,
        }
    }

    pub fn register_subscriptions(&self, registrar: &mut SubscriptionRegistrar) {
        registrar.subscribe::<UserRegisteredIntegrationEvent, _>(
            "orders.user-registered",
            "IdempotentUserRegisteredIntegrationEventHandler",
            IdempotentInboxHandler::new(
                self.pool.clone(),
                MESSAGING_SQL,
                self.wakeup.clone(),
                "Orders.UserRegisteredIntegrationEventHandler",
                Arc::new(UserRegisteredConsumer {
                    api: Arc::clone(&self.api),
                }),
                self.span_sink.clone(),
            ),
        );
        registrar.subscribe::<UserProfileUpdatedIntegrationEvent, _>(
            "orders.user-profile-updated",
            "IdempotentUserProfileUpdatedIntegrationEventHandler",
            IdempotentInboxHandler::new(
                self.pool.clone(),
                MESSAGING_SQL,
                self.wakeup.clone(),
                "Orders.UserProfileUpdatedIntegrationEventHandler",
                Arc::new(UserProfileUpdatedConsumer {
                    api: Arc::clone(&self.api),
                }),
                self.span_sink.clone(),
            ),
        );
        registrar.subscribe::<OrderStockReservedIntegrationEvent, _>(
            "orders.order-stock-reserved",
            "IdempotentOrderStockReservedIntegrationEventHandler",
            IdempotentInboxHandler::new(
                self.pool.clone(),
                MESSAGING_SQL,
                self.wakeup.clone(),
                "Orders.OrderStockReservedIntegrationEventHandler",
                Arc::new(OrderStockReservedConsumer {
                    api: Arc::clone(&self.api),
                }),
                self.span_sink.clone(),
            ),
        );
        registrar.subscribe::<OrderStockRejectedIntegrationEvent, _>(
            "orders.order-stock-rejected",
            "IdempotentOrderStockRejectedIntegrationEventHandler",
            IdempotentInboxHandler::new(
                self.pool.clone(),
                MESSAGING_SQL,
                self.wakeup.clone(),
                "Orders.OrderStockRejectedIntegrationEventHandler",
                Arc::new(OrderStockRejectedConsumer {
                    api: Arc::clone(&self.api),
                }),
                self.span_sink.clone(),
            ),
        );
        registrar.subscribe::<ShipmentDispatchedIntegrationEvent, _>(
            "orders.shipment-dispatched",
            "IdempotentShipmentDispatchedIntegrationEventHandler",
            IdempotentInboxHandler::new(
                self.pool.clone(),
                MESSAGING_SQL,
                self.wakeup.clone(),
                "Orders.ShipmentDispatchedIntegrationEventHandler",
                Arc::new(ShipmentDispatchedOrdersConsumer {
                    api: Arc::clone(&self.api),
                }),
                self.span_sink.clone(),
            ),
        );
        registrar.subscribe::<ShipmentDeliveredIntegrationEvent, _>(
            "orders.shipment-delivered",
            "IdempotentShipmentDeliveredIntegrationEventHandler",
            IdempotentInboxHandler::new(
                self.pool.clone(),
                MESSAGING_SQL,
                self.wakeup.clone(),
                "Orders.ShipmentDeliveredIntegrationEventHandler",
                Arc::new(ShipmentDeliveredOrdersConsumer {
                    api: Arc::clone(&self.api),
                }),
                self.span_sink.clone(),
            ),
        );
    }

    pub fn start_outbox(self, outbox_tracker: Arc<OutboxActivityTracker>) -> OrdersModuleRuntime {
        let dispatcher = Arc::new(OrdersOutboxDispatcher {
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
        OrdersModuleRuntime {
            api: self.api,
            schema_descriptor: RegisteredModuleSchema {
                module_name: "Orders".into(),
                schema_name: "orders".into(),
                db_context: "OrdersDbContext".into(),
            },
            outbox_handle,
        }
    }
}
