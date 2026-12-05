//! Inventory module root: module state, HTTP routes, event subscriptions and outbox wiring.
//! The API crate may only use this root and `contracts`.

pub mod contracts;
pub mod database;
pub mod domain;
pub mod features;

use crate::catalog::contracts::ProductDiscontinuedIntegrationEvent;
use crate::catalog::contracts::ProductPublishedIntegrationEvent;
use crate::inventory::domain::LowStockDetectedDomainEvent;
use crate::inventory::domain::OrderStockRejectedDomainEvent;
use crate::inventory::domain::OrderStockReservedDomainEvent;
use crate::orders::contracts::OrderCancelledIntegrationEvent;
use crate::orders::contracts::OrderPlacedIntegrationEvent;
use crate::shipments::contracts::ShipmentDispatchedIntegrationEvent;
use async_trait::async_trait;
use axum::routing::{get, post, put};
use axum::Router;
use chrono::DateTime;
use chrono::Utc;
use database::MESSAGING_SQL;
use database::{lock_order_and_track_cancellation, InventoryDb};
use features::adjust_stock::adjust_stock;
use features::adjust_stock::LowStockDetectedDomainEventHandler;
use features::cancel_purchase_order::cancel_purchase_order;
use features::commit_dispatched_stock::ShipmentDispatchedIntegrationEventHandler;
use features::get_purchase_orders::get_purchase_orders;
use features::get_stock_by_product::get_stock_by_product;
use features::get_stock_items::get_stock_items;
use features::get_stock_movements::get_stock_movements;
use features::mark_stock_discontinued::ProductDiscontinuedIntegrationEventHandler;
use features::open_purchase_order::open_purchase_order;
use features::provision_stock_item::ProductPublishedIntegrationEventHandler;
use features::receive_purchase_order::receive_purchase_order;
use features::release_order_stock::OrderCancelledIntegrationEventHandler;
use features::reserve_order_stock::OrderPlacedIntegrationEventHandler;
use features::reserve_order_stock::OrderStockRejectedDomainEventHandler;
use features::reserve_order_stock::OrderStockReservedDomainEventHandler;
use features::restock_item::restock_item;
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

/// Everything the inventory handlers need, shared by endpoints, inbox consumers and the outbox.
pub struct InventoryModule {
    pub db: InventoryDb,
    pub pool: PgPool,
    pub clock: Arc<dyn DateTimeProvider>,
    pub event_bus: Arc<dyn EventBus>,
    span_sink: Option<Arc<dyn SpanSink>>,
}

impl InventoryModule {
    pub fn new(
        pool: PgPool,
        clock: Arc<dyn DateTimeProvider>,
        event_bus: Arc<dyn EventBus>,
        span_sink: Option<Arc<dyn SpanSink>>,
    ) -> Arc<Self> {
        Arc::new(Self {
            db: InventoryDb {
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
                "/api/inventory/purchase-orders",
                get(get_purchase_orders).post(open_purchase_order),
            )
            .route(
                "/api/inventory/purchase-orders/{id}/receive",
                post(receive_purchase_order),
            )
            .route(
                "/api/inventory/purchase-orders/{id}/cancel",
                post(cancel_purchase_order),
            )
            .route("/api/inventory/stock", get(get_stock_items))
            .route(
                "/api/inventory/stock/{productId}",
                get(get_stock_by_product),
            )
            .route(
                "/api/inventory/stock/{productId}/restock",
                post(restock_item),
            )
            .route("/api/inventory/stock/{productId}/adjust", put(adjust_stock))
            .route("/api/inventory/movements", get(get_stock_movements))
            .with_state(Arc::clone(self))
    }

    pub fn register_subscriptions(self: &Arc<Self>, registrar: &mut SubscriptionRegistrar) {
        registrar.subscribe::<ProductPublishedIntegrationEvent, _>(
            "inventory.product-published",
            "IdempotentProductPublishedIntegrationEventHandler",
            self.inbox(
                "inventory.product-published",
                ProductPublishedConsumer(Arc::clone(self)),
            ),
        );
        registrar.subscribe::<ProductDiscontinuedIntegrationEvent, _>(
            "inventory.product-discontinued",
            "IdempotentProductDiscontinuedIntegrationEventHandler",
            self.inbox(
                "inventory.product-discontinued",
                ProductDiscontinuedConsumer(Arc::clone(self)),
            ),
        );
        registrar.subscribe::<OrderPlacedIntegrationEvent, _>(
            "inventory.order-placed",
            "IdempotentOrderPlacedIntegrationEventHandler",
            self.inbox(
                "inventory.order-placed",
                OrderPlacedConsumer(Arc::clone(self)),
            ),
        );
        registrar.subscribe::<OrderCancelledIntegrationEvent, _>(
            "inventory.order-cancelled",
            "IdempotentOrderCancelledIntegrationEventHandler",
            self.inbox(
                "inventory.order-cancelled",
                OrderCancelledConsumer(Arc::clone(self)),
            ),
        );
        registrar.subscribe::<ShipmentDispatchedIntegrationEvent, _>(
            "inventory.shipment-dispatched",
            "IdempotentShipmentDispatchedIntegrationEventHandler",
            self.inbox(
                "inventory.shipment-dispatched",
                ShipmentDispatchedConsumer(Arc::clone(self)),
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
            module_name: "Inventory".into(),
            schema_name: "inventory".into(),
            db_context: "InventoryDbContext".into(),
        }
    }
}

struct ProductPublishedConsumer(Arc<InventoryModule>);

#[async_trait]
impl TypedIntegrationEventHandler<ProductPublishedIntegrationEvent> for ProductPublishedConsumer {
    async fn handle(&self, event: ProductPublishedIntegrationEvent) -> Result<(), String> {
        ProductPublishedIntegrationEventHandler::handle(&self.0.db, self.0.clock.as_ref(), event)
            .await
            .map_err(|e| e.to_string())
    }
}

struct ProductDiscontinuedConsumer(Arc<InventoryModule>);

#[async_trait]
impl TypedIntegrationEventHandler<ProductDiscontinuedIntegrationEvent>
    for ProductDiscontinuedConsumer
{
    async fn handle(&self, event: ProductDiscontinuedIntegrationEvent) -> Result<(), String> {
        ProductDiscontinuedIntegrationEventHandler::handle(&self.0.db, self.0.clock.as_ref(), event)
            .await
            .map_err(|e| e.to_string())
    }
}

struct OrderPlacedConsumer(Arc<InventoryModule>);

#[async_trait]
impl TypedIntegrationEventHandler<OrderPlacedIntegrationEvent> for OrderPlacedConsumer {
    async fn handle(&self, event: OrderPlacedIntegrationEvent) -> Result<(), String> {
        if lock_order_and_track_cancellation(event.order_id, false).await? {
            return Ok(());
        }
        OrderPlacedIntegrationEventHandler::handle(&self.0.db, self.0.clock.as_ref(), event)
            .await
            .map_err(|e| e.to_string())
    }
}

struct OrderCancelledConsumer(Arc<InventoryModule>);

#[async_trait]
impl TypedIntegrationEventHandler<OrderCancelledIntegrationEvent> for OrderCancelledConsumer {
    async fn handle(&self, event: OrderCancelledIntegrationEvent) -> Result<(), String> {
        lock_order_and_track_cancellation(event.order_id, true).await?;
        OrderCancelledIntegrationEventHandler::handle(&self.0.db, self.0.clock.as_ref(), event)
            .await
            .map_err(|e| e.to_string())
    }
}

struct ShipmentDispatchedConsumer(Arc<InventoryModule>);

#[async_trait]
impl TypedIntegrationEventHandler<ShipmentDispatchedIntegrationEvent>
    for ShipmentDispatchedConsumer
{
    async fn handle(&self, event: ShipmentDispatchedIntegrationEvent) -> Result<(), String> {
        ShipmentDispatchedIntegrationEventHandler::handle(&self.0.db, self.0.clock.as_ref(), event)
            .await
            .map_err(|e| e.to_string())
    }
}

struct OutboxDispatcher(Arc<InventoryModule>);

#[async_trait]
impl ModuleOutboxDispatcher for OutboxDispatcher {
    fn handlers_for(&self, event_type: &str) -> Vec<&'static str> {
        match event_type {
            OrderStockReservedDomainEvent::EVENT_TYPE => {
                vec!["OrderStockReservedDomainEventHandler"]
            }
            OrderStockRejectedDomainEvent::EVENT_TYPE => {
                vec!["OrderStockRejectedDomainEventHandler"]
            }
            LowStockDetectedDomainEvent::EVENT_TYPE => {
                vec!["LowStockDetectedDomainEventHandler"]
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
            "OrderStockReservedDomainEventHandler" => {
                let ev: OrderStockReservedDomainEvent = serde_json::from_value(content.clone())
                    .map_err(|e| AppError::failure("Outbox.Deserialize", e.to_string()))?;
                OrderStockReservedDomainEventHandler::handle(
                    self.0.event_bus.as_ref(),
                    event_id,
                    occurred_on_utc,
                    ev,
                )
                .await
            }
            "OrderStockRejectedDomainEventHandler" => {
                let ev: OrderStockRejectedDomainEvent = serde_json::from_value(content.clone())
                    .map_err(|e| AppError::failure("Outbox.Deserialize", e.to_string()))?;
                OrderStockRejectedDomainEventHandler::handle(
                    self.0.event_bus.as_ref(),
                    event_id,
                    occurred_on_utc,
                    ev,
                )
                .await
            }
            "LowStockDetectedDomainEventHandler" => {
                let ev: LowStockDetectedDomainEvent = serde_json::from_value(content.clone())
                    .map_err(|e| AppError::failure("Outbox.Deserialize", e.to_string()))?;
                LowStockDetectedDomainEventHandler::handle(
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

pub use database::migrate_inventory_schema;
