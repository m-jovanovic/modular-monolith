//! Shipments module root: module state, HTTP routes, event subscriptions and outbox wiring.
//! The API crate may only use this root and `contracts`.

pub mod contracts;
pub mod database;
pub mod domain;
pub mod features;

use std::sync::Arc;

use async_trait::async_trait;
use axum::routing::{get, post};
use axum::Router;
use chrono::{DateTime, Utc};
use modular_monolith_common_application::{DateTimeProvider, EventBus, SpanSink};
use modular_monolith_common_domain::{AppError, AppResult};
use modular_monolith_common_event_bus::{SubscriptionRegistrar, TypedIntegrationEventHandler};
use modular_monolith_common_infrastructure::{
    spawn_module_outbox_processor, IdempotentInboxHandler, ModuleOutboxDispatcher,
    OutboxActivityTracker, OutboxWakeupSignal, RegisteredModuleSchema,
};
use sqlx::PgPool;
use tokio::task::JoinHandle;
use uuid::Uuid;

use crate::inventory::contracts::OrderStockReservedIntegrationEvent;
use crate::orders::contracts::OrderCancelledIntegrationEvent;
use database::{lock_order_and_track_cancellation, ShipmentsDb, MESSAGING_SQL};
use domain::{ShipmentDeliveredDomainEvent, ShipmentDispatchedDomainEvent};
use features::cancel_shipment_by_order::OrderCancelledIntegrationEventHandler;
use features::confirm_shipment_delivery::{confirm_delivery, ShipmentDeliveredDomainEventHandler};
use features::create_shipment_for_order::OrderStockReservedIntegrationEventHandler;
use features::dispatch_shipment::{dispatch_shipment, ShipmentDispatchedDomainEventHandler};
use features::get_shipment_by_id::get_shipment_by_id;
use features::get_shipments::get_shipments;
use features::mark_shipment_packed::mark_packed;
use features::start_shipment_picking::start_picking;

pub use database::migrate_shipments_schema;

/// Everything the shipments handlers need, shared by endpoints, inbox consumers and the outbox.
pub struct ShipmentsModule {
    pub db: ShipmentsDb,
    pub pool: PgPool,
    pub clock: Arc<dyn DateTimeProvider>,
    pub event_bus: Arc<dyn EventBus>,
    span_sink: Option<Arc<dyn SpanSink>>,
}

impl ShipmentsModule {
    pub fn new(
        pool: PgPool,
        clock: Arc<dyn DateTimeProvider>,
        event_bus: Arc<dyn EventBus>,
        span_sink: Option<Arc<dyn SpanSink>>,
    ) -> Arc<Self> {
        Arc::new(Self {
            db: ShipmentsDb {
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
            .route("/api/shipments", get(get_shipments))
            .route("/api/shipments/{id}", get(get_shipment_by_id))
            .route("/api/shipments/{id}/start-picking", post(start_picking))
            .route("/api/shipments/{id}/pack", post(mark_packed))
            .route("/api/shipments/{id}/dispatch", post(dispatch_shipment))
            .route("/api/shipments/{id}/deliver", post(confirm_delivery))
            .with_state(Arc::clone(self))
    }

    pub fn register_subscriptions(self: &Arc<Self>, registrar: &mut SubscriptionRegistrar) {
        registrar.subscribe::<OrderStockReservedIntegrationEvent, _>(
            "shipments.order-stock-reserved",
            "IdempotentOrderStockReservedIntegrationEventHandler",
            self.inbox(
                "shipments.order-stock-reserved",
                OrderStockReservedConsumer(Arc::clone(self)),
            ),
        );
        registrar.subscribe::<OrderCancelledIntegrationEvent, _>(
            "shipments.order-cancelled",
            "IdempotentOrderCancelledIntegrationEventHandler",
            self.inbox(
                "shipments.order-cancelled",
                OrderCancelledConsumer(Arc::clone(self)),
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
            module_name: "Shipments".into(),
            schema_name: "shipments".into(),
            db_context: "ShipmentsDbContext".into(),
        }
    }
}

struct OrderStockReservedConsumer(Arc<ShipmentsModule>);

#[async_trait]
impl TypedIntegrationEventHandler<OrderStockReservedIntegrationEvent>
    for OrderStockReservedConsumer
{
    async fn handle(&self, event: OrderStockReservedIntegrationEvent) -> Result<(), String> {
        // A late reservation must never create a shipment for an order that was already cancelled.
        if lock_order_and_track_cancellation(event.order_id, false).await? {
            return Ok(());
        }
        OrderStockReservedIntegrationEventHandler::handle(&self.0.db, self.0.clock.as_ref(), event)
            .await
            .map_err(|e| e.to_string())
    }
}

struct OrderCancelledConsumer(Arc<ShipmentsModule>);

#[async_trait]
impl TypedIntegrationEventHandler<OrderCancelledIntegrationEvent> for OrderCancelledConsumer {
    async fn handle(&self, event: OrderCancelledIntegrationEvent) -> Result<(), String> {
        lock_order_and_track_cancellation(event.order_id, true).await?;
        OrderCancelledIntegrationEventHandler::handle(&self.0.db, self.0.clock.as_ref(), event)
            .await
            .map_err(|e| e.to_string())
    }
}

struct OutboxDispatcher(Arc<ShipmentsModule>);

#[async_trait]
impl ModuleOutboxDispatcher for OutboxDispatcher {
    fn handlers_for(&self, event_type: &str) -> Vec<&'static str> {
        match event_type {
            ShipmentDispatchedDomainEvent::EVENT_TYPE => {
                vec!["ShipmentDispatchedDomainEventHandler"]
            }
            ShipmentDeliveredDomainEvent::EVENT_TYPE => vec!["ShipmentDeliveredDomainEventHandler"],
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
        let bus = self.0.event_bus.as_ref();
        match handler_name {
            "ShipmentDispatchedDomainEventHandler" => {
                ShipmentDispatchedDomainEventHandler::handle(
                    bus,
                    event_id,
                    occurred_on_utc,
                    deserialize(content)?,
                )
                .await
            }
            "ShipmentDeliveredDomainEventHandler" => {
                ShipmentDeliveredDomainEventHandler::handle(
                    bus,
                    event_id,
                    occurred_on_utc,
                    deserialize(content)?,
                )
                .await
            }
            _ => Ok(()),
        }
    }
}

fn deserialize<T: serde::de::DeserializeOwned>(content: &serde_json::Value) -> AppResult<T> {
    serde_json::from_value(content.clone())
        .map_err(|e| AppError::failure("Outbox.Deserialize", e.to_string()))
}
