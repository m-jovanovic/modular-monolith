use orbit_common_application::DateTimeProvider;
use orbit_common_domain::OrbitResult;
use orbit_inventory_integration_events::OrderStockRejectedIntegrationEvent;

use crate::abstractions::OrdersRepository;

use super::RejectOrderStockHandler;

pub struct OrderStockRejectedIntegrationEventHandler;

impl OrderStockRejectedIntegrationEventHandler {
    pub async fn handle(
        repo: &dyn OrdersRepository,
        clock: &dyn DateTimeProvider,
        ev: OrderStockRejectedIntegrationEvent,
    ) -> OrbitResult<()> {
        RejectOrderStockHandler::handle(repo, clock, ev.order_id, &ev.reason).await
    }
}
