use orbit_common_application::DateTimeProvider;
use orbit_common_domain::OrbitResult;
use orbit_orders_integration_events::OrderCancelledIntegrationEvent;

use crate::abstractions::ShipmentsRepository;

use super::CancelShipmentByOrderHandler;

pub struct OrderCancelledIntegrationEventHandler;

impl OrderCancelledIntegrationEventHandler {
    pub async fn handle(
        repo: &dyn ShipmentsRepository,
        clock: &dyn DateTimeProvider,
        ev: OrderCancelledIntegrationEvent,
    ) -> OrbitResult<()> {
        CancelShipmentByOrderHandler::handle(repo, clock, ev.order_id).await
    }
}
