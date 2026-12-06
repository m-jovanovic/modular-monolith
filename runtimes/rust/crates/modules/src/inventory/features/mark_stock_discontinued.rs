use crate::catalog::contracts::ProductDiscontinuedIntegrationEvent;
use crate::inventory::database::InventoryDb;
use modular_monolith_common_application::DateTimeProvider;
use modular_monolith_common_domain::AppResult;
use uuid::Uuid;

pub struct MarkStockDiscontinuedHandler;

impl MarkStockDiscontinuedHandler {
    pub async fn handle(
        db: &InventoryDb,
        clock: &dyn DateTimeProvider,
        product_id: Uuid,
    ) -> AppResult<()> {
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
    ) -> AppResult<()> {
        MarkStockDiscontinuedHandler::handle(db, clock, ev.product_id).await
    }
}
