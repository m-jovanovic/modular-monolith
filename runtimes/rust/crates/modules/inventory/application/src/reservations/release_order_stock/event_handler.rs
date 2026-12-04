use orbit_common_application::DateTimeProvider;
use orbit_common_domain::OrbitResult;
use orbit_orders_integration_events::OrderCancelledIntegrationEvent;

use crate::abstractions::InventoryRepository;

use super::ReleaseOrderStockHandler;

pub struct OrderCancelledIntegrationEventHandler;

impl OrderCancelledIntegrationEventHandler {
    pub async fn handle(
        repo: &dyn InventoryRepository,
        clock: &dyn DateTimeProvider,
        ev: OrderCancelledIntegrationEvent,
    ) -> OrbitResult<()> {
        ReleaseOrderStockHandler::handle(repo, clock, ev.order_id, &ev.order_number).await
    }
}
