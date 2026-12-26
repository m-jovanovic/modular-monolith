//! Orders module root: module state, HTTP routes, event subscriptions and outbox wiring.
//! The API crate may only use this root and `contracts`.

pub mod contracts;
pub mod database;
pub mod domain;
pub mod features;

use crate::catalog::contracts::CatalogPublicApi;
use crate::inventory::contracts::OrderStockRejectedIntegrationEvent;
use crate::inventory::contracts::OrderStockReservedIntegrationEvent;
use crate::orders::domain::OrderCancelledDomainEvent;
use crate::orders::domain::OrderPlacedDomainEvent;
use crate::shipments::contracts::OrderCancellationAcceptedIntegrationEvent;
use crate::shipments::contracts::ShipmentDeliveredIntegrationEvent;
use crate::shipments::contracts::ShipmentDispatchedIntegrationEvent;
use crate::shipments::contracts::ShipmentFulfilmentStartedIntegrationEvent;
use crate::users::contracts::UserProfileUpdatedIntegrationEvent;
use crate::users::contracts::UserRegisteredIntegrationEvent;
use database::OrdersDb;
use database::SCHEMA;
use features::cancel_order::cancel_order;
use features::cancel_order::OrderCancelledDomainEventHandler;
use features::confirm_order_cancellation::ConfirmOrderCancellationHandler;
use features::confirm_order_stock::ConfirmOrderStockHandler;
use features::get_order_by_id::get_order_by_id;
use features::get_orders::get_orders;
use features::get_orders_overview::get_orders_overview;
use features::mark_order_delivered::MarkOrderDeliveredHandler;
use features::mark_order_fulfilment_started::MarkOrderFulfilmentStartedHandler;
use features::mark_order_shipped::MarkOrderShippedHandler;
use features::place_order::place_order;
use features::place_order::OrderPlacedDomainEventHandler;
use features::reject_order_stock::RejectOrderStockHandler;
use features::update_customer_profile::UserProfileUpdatedIntegrationEventHandler;
use features::upsert_customer::UserRegisteredIntegrationEventHandler;
use modular_monolith_common::database::OutboxWakeupSignal;
use modular_monolith_common::database::RegisteredModuleSchema;
use modular_monolith_common::inbox::Inbox;
use modular_monolith_common::kernel::Clock;
use modular_monolith_common::module::ModuleContext;
use modular_monolith_common::outbox::OutboxProcessor;
use modular_monolith_common::outbox::OutboxRoutes;
use modular_monolith_common::web::ApiRouter;
use sqlx::PgPool;
use std::sync::Arc;

pub use database::migrate_orders_schema;

/// Everything the orders handlers need, shared by endpoints, inbox consumers and the outbox.
pub struct OrdersModule {
    pub db: OrdersDb,
    pub pool: PgPool,
    pub clock: Clock,
    pub catalog_public_api: Arc<dyn CatalogPublicApi>,
    outbox: Arc<OutboxProcessor>,
}

impl OrdersModule {
    pub fn new(ctx: &ModuleContext, catalog_public_api: Arc<dyn CatalogPublicApi>) -> Arc<Self> {
        let wakeup = OutboxWakeupSignal::new();
        let mut routes = OutboxRoutes::default();
        let bus = Arc::clone(&ctx.event_bus);
        routes.on(
            OrderPlacedDomainEvent::EVENT_TYPE,
            "OrderPlacedDomainEventHandler",
            move |id, at, ev| {
                let bus = Arc::clone(&bus);
                async move { OrderPlacedDomainEventHandler::handle(bus.as_ref(), id, at, ev).await }
            },
        );
        let bus = Arc::clone(&ctx.event_bus);
        routes.on(
            OrderCancelledDomainEvent::EVENT_TYPE,
            "OrderCancelledDomainEventHandler",
            move |id, at, ev| {
                let bus = Arc::clone(&bus);
                async move { OrderCancelledDomainEventHandler::handle(bus.as_ref(), id, at, ev).await }
            },
        );
        let outbox = Arc::new(OutboxProcessor::new(
            ctx.pool.clone(),
            SCHEMA,
            "OrdersDbContext",
            routes,
            wakeup.clone(),
            ctx.outbox_options,
            ctx.span_sink.clone(),
        ));

        let module = Arc::new(Self {
            db: OrdersDb {
                pool: ctx.pool.clone(),
                wakeup: wakeup.clone(),
            },
            pool: ctx.pool.clone(),
            clock: ctx.clock,
            catalog_public_api,
            outbox,
        });
        module.subscribe(ctx, &wakeup);
        module
    }

    fn subscribe(self: &Arc<Self>, ctx: &ModuleContext, wakeup: &OutboxWakeupSignal) {
        let inbox = Inbox::new(
            ctx.pool.clone(),
            SCHEMA,
            wakeup.clone(),
            ctx.span_sink.clone(),
        );
        let subs = ctx.subscriptions.as_ref();

        inbox.subscribe(
            subs,
            self,
            "orders.user-registered",
            "UserRegisteredIntegrationEventHandler",
            |m, event: UserRegisteredIntegrationEvent| async move {
                UserRegisteredIntegrationEventHandler::handle(&m.db, &m.clock, event).await
            },
        );
        inbox.subscribe(
            subs,
            self,
            "orders.user-profile-updated",
            "UserProfileUpdatedIntegrationEventHandler",
            |m, event: UserProfileUpdatedIntegrationEvent| async move {
                UserProfileUpdatedIntegrationEventHandler::handle(&m.db, &m.clock, event).await
            },
        );
        inbox.subscribe(
            subs,
            self,
            "orders.order-stock-reserved",
            "OrderStockReservedIntegrationEventHandler",
            |m, event: OrderStockReservedIntegrationEvent| async move {
                ConfirmOrderStockHandler::handle(&m.db, &m.clock, event.order_id).await
            },
        );
        inbox.subscribe(
            subs,
            self,
            "orders.order-stock-rejected",
            "OrderStockRejectedIntegrationEventHandler",
            |m, event: OrderStockRejectedIntegrationEvent| async move {
                RejectOrderStockHandler::handle(&m.db, &m.clock, event.order_id, &event.reason)
                    .await
            },
        );
        inbox.subscribe(
            subs,
            self,
            "orders.order-cancellation-accepted",
            "OrderCancellationAcceptedIntegrationEventHandler",
            |m, event: OrderCancellationAcceptedIntegrationEvent| async move {
                ConfirmOrderCancellationHandler::handle(&m.db, &m.clock, event.order_id).await
            },
        );
        inbox.subscribe(
            subs,
            self,
            "orders.shipment-dispatched",
            "ShipmentDispatchedIntegrationEventHandler",
            |m, event: ShipmentDispatchedIntegrationEvent| async move {
                MarkOrderShippedHandler::handle(
                    &m.db,
                    &m.clock,
                    event.order_id,
                    &event.carrier,
                    &event.tracking_code,
                )
                .await
            },
        );
        inbox.subscribe(
            subs,
            self,
            "orders.shipment-fulfilment-started",
            "ShipmentFulfilmentStartedIntegrationEventHandler",
            |m, event: ShipmentFulfilmentStartedIntegrationEvent| async move {
                MarkOrderFulfilmentStartedHandler::handle(&m.db, &m.clock, event.order_id).await
            },
        );
        inbox.subscribe(
            subs,
            self,
            "orders.shipment-delivered",
            "ShipmentDeliveredIntegrationEventHandler",
            |m, event: ShipmentDeliveredIntegrationEvent| async move {
                MarkOrderDeliveredHandler::handle(&m.db, &m.clock, event.order_id).await
            },
        );
    }

    pub fn router(self: &Arc<Self>) -> ApiRouter {
        ApiRouter::new()
            .get("/api/orders", get_orders)
            .post("/api/orders", place_order)
            .get("/api/orders/overview", get_orders_overview)
            .get("/api/orders/{id}", get_order_by_id)
            .post("/api/orders/{id}/cancel", cancel_order)
            .with_state(Arc::clone(self))
    }

    pub fn outbox(&self) -> Arc<OutboxProcessor> {
        Arc::clone(&self.outbox)
    }

    pub fn schema_descriptor() -> RegisteredModuleSchema {
        RegisteredModuleSchema {
            module_name: "Orders".into(),
            schema_name: SCHEMA.into(),
            db_context: "OrdersDbContext".into(),
        }
    }
}
