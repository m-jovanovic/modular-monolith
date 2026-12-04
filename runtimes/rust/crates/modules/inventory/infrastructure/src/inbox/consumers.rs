use std::sync::Arc;

use async_trait::async_trait;
use orbit_catalog_integration_events::{
    ProductDiscontinuedIntegrationEvent, ProductPublishedIntegrationEvent,
};
use orbit_common_event_bus::TypedIntegrationEventHandler;
use orbit_inventory_application::InventoryModuleApi;
use orbit_orders_integration_events::{OrderCancelledIntegrationEvent, OrderPlacedIntegrationEvent};
use orbit_shipments_integration_events::ShipmentDispatchedIntegrationEvent;

pub(crate) struct ProductPublishedConsumer {
    pub(crate) api: Arc<InventoryModuleApi>,
}

#[async_trait]
impl TypedIntegrationEventHandler<ProductPublishedIntegrationEvent> for ProductPublishedConsumer {
    async fn handle(&self, event: ProductPublishedIntegrationEvent) -> Result<(), String> {
        self.api
            .handle_product_published(event)
            .await
            .map_err(|e| e.to_string())
    }
}

pub(crate) struct ProductDiscontinuedConsumer {
    pub(crate) api: Arc<InventoryModuleApi>,
}

#[async_trait]
impl TypedIntegrationEventHandler<ProductDiscontinuedIntegrationEvent>
    for ProductDiscontinuedConsumer
{
    async fn handle(&self, event: ProductDiscontinuedIntegrationEvent) -> Result<(), String> {
        self.api
            .handle_product_discontinued(event)
            .await
            .map_err(|e| e.to_string())
    }
}

pub(crate) struct OrderPlacedConsumer {
    pub(crate) api: Arc<InventoryModuleApi>,
}

#[async_trait]
impl TypedIntegrationEventHandler<OrderPlacedIntegrationEvent> for OrderPlacedConsumer {
    async fn handle(&self, event: OrderPlacedIntegrationEvent) -> Result<(), String> {
        self.api
            .handle_order_placed(event)
            .await
            .map_err(|e| e.to_string())
    }
}

pub(crate) struct OrderCancelledConsumer {
    pub(crate) api: Arc<InventoryModuleApi>,
}

#[async_trait]
impl TypedIntegrationEventHandler<OrderCancelledIntegrationEvent> for OrderCancelledConsumer {
    async fn handle(&self, event: OrderCancelledIntegrationEvent) -> Result<(), String> {
        self.api
            .handle_order_cancelled(event)
            .await
            .map_err(|e| e.to_string())
    }
}

pub(crate) struct ShipmentDispatchedConsumer {
    pub(crate) api: Arc<InventoryModuleApi>,
}

#[async_trait]
impl TypedIntegrationEventHandler<ShipmentDispatchedIntegrationEvent>
    for ShipmentDispatchedConsumer
{
    async fn handle(&self, event: ShipmentDispatchedIntegrationEvent) -> Result<(), String> {
        self.api
            .handle_shipment_dispatched(event)
            .await
            .map_err(|e| e.to_string())
    }
}
