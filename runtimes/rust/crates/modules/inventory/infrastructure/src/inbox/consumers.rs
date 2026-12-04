use std::sync::Arc;

use async_trait::async_trait;
use orbit_catalog_integration_events::{
    ProductDiscontinuedIntegrationEvent, ProductPublishedIntegrationEvent,
};
use orbit_common_event_bus::TypedIntegrationEventHandler;
use orbit_inventory_application::InventoryModuleApi;
use orbit_orders_integration_events::{OrderCancelledIntegrationEvent, OrderPlacedIntegrationEvent};
use orbit_shipments_integration_events::ShipmentDispatchedIntegrationEvent;

// Called inside the inbox transaction so cancellation and creation serialize for this order.
async fn order_cancelled(order_id: uuid::Uuid, cancel: bool) -> Result<bool, String> {
    let shared = orbit_common_infrastructure::try_active_module_tx("inventory")
        .ok_or("Missing inbox transaction")?;
    let mut guard = shared.tx.lock().await;
    let tx = guard.as_mut().ok_or("Closed inbox transaction")?;
    sqlx::query("SELECT pg_advisory_xact_lock(hashtextextended($1::uuid::text, 0))")
        .bind(order_id).execute(&mut **tx).await.map_err(|e| e.to_string())?;
    if cancel {
        sqlx::query("INSERT INTO inventory.cancelled_orders (order_id) VALUES ($1) ON CONFLICT DO NOTHING")
            .bind(order_id).execute(&mut **tx).await.map_err(|e| e.to_string())?;
        return Ok(true);
    }
    sqlx::query_scalar("SELECT EXISTS(SELECT 1 FROM inventory.cancelled_orders WHERE order_id = $1)")
        .bind(order_id).fetch_one(&mut **tx).await.map_err(|e| e.to_string())
}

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
        if order_cancelled(event.order_id, false).await? { return Ok(()); }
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
        order_cancelled(event.order_id, true).await?;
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
