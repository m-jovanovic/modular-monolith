use orbit_common_application::DateTimeProvider;
use orbit_common_domain::OrbitResult;
use orbit_inventory_integration_events::OrderStockReservedIntegrationEvent;

use crate::abstractions::OrdersRepository;

use super::ConfirmOrderStockHandler;

pub struct OrderStockReservedIntegrationEventHandler;

impl OrderStockReservedIntegrationEventHandler {
    pub async fn handle(
        repo: &dyn OrdersRepository,
        clock: &dyn DateTimeProvider,
        ev: OrderStockReservedIntegrationEvent,
    ) -> OrbitResult<()> {
        ConfirmOrderStockHandler::handle(repo, clock, ev.order_id).await
    }
}
