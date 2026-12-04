use orbit_catalog_integration_events::ProductPublishedIntegrationEvent;
use orbit_common_application::DateTimeProvider;
use orbit_common_domain::OrbitResult;

use crate::abstractions::InventoryRepository;

use super::ProvisionStockItemHandler;

pub struct ProductPublishedIntegrationEventHandler;

impl ProductPublishedIntegrationEventHandler {
    pub async fn handle(
        repo: &dyn InventoryRepository,
        clock: &dyn DateTimeProvider,
        ev: ProductPublishedIntegrationEvent,
    ) -> OrbitResult<()> {
        ProvisionStockItemHandler::handle(
            repo,
            clock,
            ev.product_id,
            &ev.sku,
            &ev.name,
            ev.initial_stock_quantity,
            ev.reorder_threshold,
        )
        .await
    }
}
