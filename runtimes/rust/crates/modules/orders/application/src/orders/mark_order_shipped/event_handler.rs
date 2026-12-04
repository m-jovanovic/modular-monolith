use orbit_common_application::DateTimeProvider;
use orbit_common_domain::OrbitResult;
use orbit_shipments_integration_events::ShipmentDispatchedIntegrationEvent;

use crate::abstractions::OrdersRepository;

use super::MarkOrderShippedHandler;

pub struct ShipmentDispatchedIntegrationEventHandler;

impl ShipmentDispatchedIntegrationEventHandler {
    pub async fn handle(
        repo: &dyn OrdersRepository,
        clock: &dyn DateTimeProvider,
        ev: ShipmentDispatchedIntegrationEvent,
    ) -> OrbitResult<()> {
        MarkOrderShippedHandler::handle(repo, clock, ev.order_id, &ev.carrier, &ev.tracking_code)
            .await
    }
}
