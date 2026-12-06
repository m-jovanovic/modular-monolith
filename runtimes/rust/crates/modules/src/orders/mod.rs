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
use crate::shipments::contracts::ShipmentDeliveredIntegrationEvent;
use crate::shipments::contracts::ShipmentDispatchedIntegrationEvent;
use crate::users::contracts::UserProfileUpdatedIntegrationEvent;
use crate::users::contracts::UserRegisteredIntegrationEvent;
use async_trait::async_trait;
use axum::routing::get;
use axum::routing::post;
use axum::Router;
use chrono::DateTime;
use chrono::Utc;
use database::OrdersDb;
use database::MESSAGING_SQL;
use features::cancel_order::cancel_order;
use features::cancel_order::OrderCancelledDomainEventHandler;
use features::confirm_order_stock::OrderStockReservedIntegrationEventHandler;
use features::get_order_by_id::get_order_by_id;
use features::get_orders::get_orders;
use features::get_orders_overview::get_orders_overview;
use features::mark_order_delivered::ShipmentDeliveredIntegrationEventHandler;
use features::mark_order_shipped::ShipmentDispatchedIntegrationEventHandler;
use features::place_order::place_order;
use features::place_order::OrderPlacedDomainEventHandler;
use features::reject_order_stock::OrderStockRejectedIntegrationEventHandler;
use features::update_customer_profile::UserProfileUpdatedIntegrationEventHandler;
use features::upsert_customer::UserRegisteredIntegrationEventHandler;
use modular_monolith_common_application::DateTimeProvider;
use modular_monolith_common_application::EventBus;
use modular_monolith_common_application::SpanSink;
use modular_monolith_common_domain::AppError;
use modular_monolith_common_domain::AppResult;
use modular_monolith_common_event_bus::SubscriptionRegistrar;
use modular_monolith_common_event_bus::TypedIntegrationEventHandler;
use modular_monolith_common_infrastructure::spawn_module_outbox_processor;
use modular_monolith_common_infrastructure::IdempotentInboxHandler;
use modular_monolith_common_infrastructure::ModuleOutboxDispatcher;
use modular_monolith_common_infrastructure::OutboxActivityTracker;
use modular_monolith_common_infrastructure::OutboxWakeupSignal;
use modular_monolith_common_infrastructure::RegisteredModuleSchema;
use sqlx::PgPool;
use std::sync::Arc;
use tokio::task::JoinHandle;
use uuid::Uuid;

/// Everything the orders handlers need, shared by endpoints, inbox consumers and the outbox.
pub struct OrdersModule {
    pub db: OrdersDb,
    pub pool: PgPool,
    pub clock: Arc<dyn DateTimeProvider>,
    pub event_bus: Arc<dyn EventBus>,
    pub catalog_public_api: Arc<dyn CatalogPublicApi>,
    span_sink: Option<Arc<dyn SpanSink>>,
}

impl OrdersModule {
    pub fn new(
        pool: PgPool,
        catalog_public_api: Arc<dyn CatalogPublicApi>,
        clock: Arc<dyn DateTimeProvider>,
        event_bus: Arc<dyn EventBus>,
        span_sink: Option<Arc<dyn SpanSink>>,
    ) -> Arc<Self> {
        Arc::new(Self {
            db: OrdersDb {
                pool: pool.clone(),
                wakeup: OutboxWakeupSignal::new(),
            },
            pool,
            clock,
            event_bus,
            catalog_public_api,
            span_sink,
        })
    }

    pub fn router(self: &Arc<Self>) -> Router {
        Router::new()
            .route("/api/orders", get(get_orders).post(place_order))
            .route("/api/orders/overview", get(get_orders_overview))
            .route("/api/orders/{id}", get(get_order_by_id))
            .route("/api/orders/{id}/cancel", post(cancel_order))
            .with_state(Arc::clone(self))
    }

    pub fn register_subscriptions(self: &Arc<Self>, registrar: &mut SubscriptionRegistrar) {
        registrar.subscribe::<UserRegisteredIntegrationEvent, _>(
            "orders.user-registered",
            "IdempotentUserRegisteredIntegrationEventHandler",
            self.inbox(
                "orders.user-registered",
                UserRegisteredConsumer(Arc::clone(self)),
            ),
        );
        registrar.subscribe::<UserProfileUpdatedIntegrationEvent, _>(
            "orders.user-profile-updated",
            "IdempotentUserProfileUpdatedIntegrationEventHandler",
            self.inbox(
                "orders.user-profile-updated",
                UserProfileUpdatedConsumer(Arc::clone(self)),
            ),
        );
        registrar.subscribe::<OrderStockReservedIntegrationEvent, _>(
            "orders.order-stock-reserved",
            "IdempotentOrderStockReservedIntegrationEventHandler",
            self.inbox(
                "orders.order-stock-reserved",
                OrderStockReservedConsumer(Arc::clone(self)),
            ),
        );
        registrar.subscribe::<OrderStockRejectedIntegrationEvent, _>(
            "orders.order-stock-rejected",
            "IdempotentOrderStockRejectedIntegrationEventHandler",
            self.inbox(
                "orders.order-stock-rejected",
                OrderStockRejectedConsumer(Arc::clone(self)),
            ),
        );
        registrar.subscribe::<ShipmentDispatchedIntegrationEvent, _>(
            "orders.shipment-dispatched",
            "IdempotentShipmentDispatchedIntegrationEventHandler",
            self.inbox(
                "orders.shipment-dispatched",
                ShipmentDispatchedOrdersConsumer(Arc::clone(self)),
            ),
        );
        registrar.subscribe::<ShipmentDeliveredIntegrationEvent, _>(
            "orders.shipment-delivered",
            "IdempotentShipmentDeliveredIntegrationEventHandler",
            self.inbox(
                "orders.shipment-delivered",
                ShipmentDeliveredOrdersConsumer(Arc::clone(self)),
            ),
        );
    }

    fn inbox<E, H>(&self, consumer: &'static str, handler: H) -> Arc<IdempotentInboxHandler<E, H>> {
        IdempotentInboxHandler::new(
            self.pool.clone(),
            MESSAGING_SQL,
            self.db.wakeup.clone(),
            consumer,
            Arc::new(handler),
            self.span_sink.clone(),
        )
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
            module_name: "Orders".into(),
            schema_name: "orders".into(),
            db_context: "OrdersDbContext".into(),
        }
    }
}

struct UserRegisteredConsumer(Arc<OrdersModule>);

#[async_trait]
impl TypedIntegrationEventHandler<UserRegisteredIntegrationEvent> for UserRegisteredConsumer {
    async fn handle(&self, event: UserRegisteredIntegrationEvent) -> Result<(), String> {
        UserRegisteredIntegrationEventHandler::handle(&self.0.db, self.0.clock.as_ref(), event)
            .await
            .map_err(|e| e.to_string())
    }
}

struct UserProfileUpdatedConsumer(Arc<OrdersModule>);

#[async_trait]
impl TypedIntegrationEventHandler<UserProfileUpdatedIntegrationEvent>
    for UserProfileUpdatedConsumer
{
    async fn handle(&self, event: UserProfileUpdatedIntegrationEvent) -> Result<(), String> {
        UserProfileUpdatedIntegrationEventHandler::handle(&self.0.db, event)
            .await
            .map_err(|e| e.to_string())
    }
}

struct OrderStockReservedConsumer(Arc<OrdersModule>);

#[async_trait]
impl TypedIntegrationEventHandler<OrderStockReservedIntegrationEvent>
    for OrderStockReservedConsumer
{
    async fn handle(&self, event: OrderStockReservedIntegrationEvent) -> Result<(), String> {
        OrderStockReservedIntegrationEventHandler::handle(&self.0.db, self.0.clock.as_ref(), event)
            .await
            .map_err(|e| e.to_string())
    }
}

struct OrderStockRejectedConsumer(Arc<OrdersModule>);

#[async_trait]
impl TypedIntegrationEventHandler<OrderStockRejectedIntegrationEvent>
    for OrderStockRejectedConsumer
{
    async fn handle(&self, event: OrderStockRejectedIntegrationEvent) -> Result<(), String> {
        OrderStockRejectedIntegrationEventHandler::handle(&self.0.db, self.0.clock.as_ref(), event)
            .await
            .map_err(|e| e.to_string())
    }
}

struct ShipmentDispatchedOrdersConsumer(Arc<OrdersModule>);

#[async_trait]
impl TypedIntegrationEventHandler<ShipmentDispatchedIntegrationEvent>
    for ShipmentDispatchedOrdersConsumer
{
    async fn handle(&self, event: ShipmentDispatchedIntegrationEvent) -> Result<(), String> {
        ShipmentDispatchedIntegrationEventHandler::handle(&self.0.db, self.0.clock.as_ref(), event)
            .await
            .map_err(|e| e.to_string())
    }
}

struct ShipmentDeliveredOrdersConsumer(Arc<OrdersModule>);

#[async_trait]
impl TypedIntegrationEventHandler<ShipmentDeliveredIntegrationEvent>
    for ShipmentDeliveredOrdersConsumer
{
    async fn handle(&self, event: ShipmentDeliveredIntegrationEvent) -> Result<(), String> {
        ShipmentDeliveredIntegrationEventHandler::handle(&self.0.db, self.0.clock.as_ref(), event)
            .await
            .map_err(|e| e.to_string())
    }
}

struct OutboxDispatcher(Arc<OrdersModule>);

#[async_trait]
impl ModuleOutboxDispatcher for OutboxDispatcher {
    fn handlers_for(&self, event_type: &str) -> Vec<&'static str> {
        match event_type {
            OrderPlacedDomainEvent::EVENT_TYPE => vec!["OrderPlacedDomainEventHandler"],
            OrderCancelledDomainEvent::EVENT_TYPE => vec!["OrderCancelledDomainEventHandler"],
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
            "OrderPlacedDomainEventHandler" => {
                let ev: OrderPlacedDomainEvent = serde_json::from_value(content.clone())
                    .map_err(|e| AppError::failure("Outbox.Deserialize", e.to_string()))?;
                OrderPlacedDomainEventHandler::handle(
                    self.0.event_bus.as_ref(),
                    event_id,
                    occurred_on_utc,
                    ev,
                )
                .await
            }
            "OrderCancelledDomainEventHandler" => {
                let ev: OrderCancelledDomainEvent = serde_json::from_value(content.clone())
                    .map_err(|e| AppError::failure("Outbox.Deserialize", e.to_string()))?;
                OrderCancelledDomainEventHandler::handle(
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

pub use database::migrate_orders_schema;
