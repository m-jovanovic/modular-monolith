use crate::catalog::contracts::ProductDiscontinuedIntegrationEvent;
use crate::inventory::database::InventoryDb;
use orbit_common_application::DateTimeProvider;
use orbit_common_domain::OrbitResult;
use uuid::Uuid;

pub struct MarkStockDiscontinuedHandler;

impl MarkStockDiscontinuedHandler {
    pub async fn handle(
        db: &InventoryDb,
        clock: &dyn DateTimeProvider,
        product_id: Uuid,
    ) -> OrbitResult<()> {
        let Some(mut item) = db.get_by_product_id(product_id).await? else {
            return Ok(());
        };
        item.mark_discontinued(clock.utc_now());
        let events = item.take_domain_events();
        db.update_stock_with_movement(&item, None, &events).await
    }
}

pub struct ProductDiscontinuedIntegrationEventHandler;

impl ProductDiscontinuedIntegrationEventHandler {
    pub async fn handle(
        db: &InventoryDb,
        clock: &dyn DateTimeProvider,
        ev: ProductDiscontinuedIntegrationEvent,
    ) -> OrbitResult<()> {
        MarkStockDiscontinuedHandler::handle(db, clock, ev.product_id).await
    }
}
