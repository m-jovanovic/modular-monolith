use orbit_common_application::DateTimeProvider;
use orbit_common_domain::OrbitResult;
use orbit_shipments_integration_events::ShipmentDeliveredIntegrationEvent;

use crate::abstractions::OrdersRepository;

use super::MarkOrderDeliveredHandler;

pub struct ShipmentDeliveredIntegrationEventHandler;

impl ShipmentDeliveredIntegrationEventHandler {
    pub async fn handle(
        repo: &dyn OrdersRepository,
        clock: &dyn DateTimeProvider,
        ev: ShipmentDeliveredIntegrationEvent,
    ) -> OrbitResult<()> {
        MarkOrderDeliveredHandler::handle(repo, clock, ev.order_id).await
    }
}
