use orbit_catalog_integration_events::ProductDiscontinuedIntegrationEvent;
use orbit_common_application::DateTimeProvider;
use orbit_common_domain::OrbitResult;

use crate::abstractions::InventoryRepository;

use super::MarkStockDiscontinuedHandler;

pub struct ProductDiscontinuedIntegrationEventHandler;

impl ProductDiscontinuedIntegrationEventHandler {
    pub async fn handle(
        repo: &dyn InventoryRepository,
        clock: &dyn DateTimeProvider,
        ev: ProductDiscontinuedIntegrationEvent,
    ) -> OrbitResult<()> {
        MarkStockDiscontinuedHandler::handle(repo, clock, ev.product_id).await
    }
}
