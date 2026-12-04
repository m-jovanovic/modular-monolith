use std::sync::Arc;

use async_trait::async_trait;
use orbit_common_event_bus::TypedIntegrationEventHandler;
use orbit_inventory_integration_events::OrderStockReservedIntegrationEvent;
use orbit_orders_integration_events::OrderCancelledIntegrationEvent;
use orbit_shipments_application::ShipmentsModuleApi;

pub(crate) struct OrderStockReservedShipmentsConsumer {
    pub(crate) api: Arc<ShipmentsModuleApi>,
}

#[async_trait]
impl TypedIntegrationEventHandler<OrderStockReservedIntegrationEvent>
    for OrderStockReservedShipmentsConsumer
{
    async fn handle(&self, event: OrderStockReservedIntegrationEvent) -> Result<(), String> {
        self.api
            .handle_order_stock_reserved(event)
            .await
            .map_err(|e| e.to_string())
    }
}

pub(crate) struct OrderCancelledShipmentsConsumer {
    pub(crate) api: Arc<ShipmentsModuleApi>,
}

#[async_trait]
impl TypedIntegrationEventHandler<OrderCancelledIntegrationEvent>
    for OrderCancelledShipmentsConsumer
{
    async fn handle(&self, event: OrderCancelledIntegrationEvent) -> Result<(), String> {
        self.api
            .handle_order_cancelled(event)
            .await
            .map_err(|e| e.to_string())
    }
}
