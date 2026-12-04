use std::sync::Arc;

use async_trait::async_trait;
use orbit_common_event_bus::TypedIntegrationEventHandler;
use orbit_inventory_integration_events::OrderStockReservedIntegrationEvent;
use orbit_orders_integration_events::OrderCancelledIntegrationEvent;
use orbit_shipments_application::ShipmentsModuleApi;

// Called inside the inbox transaction so cancellation and creation serialize for this order.
async fn order_cancelled(order_id: uuid::Uuid, cancel: bool) -> Result<bool, String> {
    let shared = orbit_common_infrastructure::try_active_module_tx("shipments")
        .ok_or("Missing inbox transaction")?;
    let mut guard = shared.tx.lock().await;
    let tx = guard.as_mut().ok_or("Closed inbox transaction")?;
    sqlx::query("SELECT pg_advisory_xact_lock(hashtextextended($1::uuid::text, 0))")
        .bind(order_id).execute(&mut **tx).await.map_err(|e| e.to_string())?;
    if cancel {
        sqlx::query("INSERT INTO shipments.cancelled_orders (order_id) VALUES ($1) ON CONFLICT DO NOTHING")
            .bind(order_id).execute(&mut **tx).await.map_err(|e| e.to_string())?;
        return Ok(true);
    }
    sqlx::query_scalar("SELECT EXISTS(SELECT 1 FROM shipments.cancelled_orders WHERE order_id = $1)")
        .bind(order_id).fetch_one(&mut **tx).await.map_err(|e| e.to_string())
}

pub(crate) struct OrderStockReservedShipmentsConsumer {
    pub(crate) api: Arc<ShipmentsModuleApi>,
}

#[async_trait]
impl TypedIntegrationEventHandler<OrderStockReservedIntegrationEvent>
    for OrderStockReservedShipmentsConsumer
{
    async fn handle(&self, event: OrderStockReservedIntegrationEvent) -> Result<(), String> {
        if order_cancelled(event.order_id, false).await? { return Ok(()); }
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
        order_cancelled(event.order_id, true).await?;
        self.api
            .handle_order_cancelled(event)
            .await
            .map_err(|e| e.to_string())
    }
}
