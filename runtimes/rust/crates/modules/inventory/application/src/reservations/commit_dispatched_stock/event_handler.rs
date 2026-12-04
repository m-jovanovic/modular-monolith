use orbit_common_application::DateTimeProvider;
use orbit_common_domain::OrbitResult;
use orbit_shipments_integration_events::ShipmentDispatchedIntegrationEvent;

use crate::abstractions::InventoryRepository;

use super::CommitDispatchedStockHandler;

pub struct ShipmentDispatchedIntegrationEventHandler;

impl ShipmentDispatchedIntegrationEventHandler {
    pub async fn handle(
        repo: &dyn InventoryRepository,
        clock: &dyn DateTimeProvider,
        ev: ShipmentDispatchedIntegrationEvent,
    ) -> OrbitResult<()> {
        CommitDispatchedStockHandler::handle(repo, clock, ev.order_id, &ev.shipment_number).await
    }
}
