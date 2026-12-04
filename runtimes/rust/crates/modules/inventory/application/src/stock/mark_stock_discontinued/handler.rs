use orbit_common_application::DateTimeProvider;
use orbit_common_domain::OrbitResult;
use uuid::Uuid;

use crate::abstractions::InventoryRepository;

pub struct MarkStockDiscontinuedHandler;

impl MarkStockDiscontinuedHandler {
    pub async fn handle(
        repo: &dyn InventoryRepository,
        clock: &dyn DateTimeProvider,
        product_id: Uuid,
    ) -> OrbitResult<()> {
        let Some(mut item) = repo.get_by_product_id(product_id).await? else {
            return Ok(());
        };
        item.mark_discontinued(clock.utc_now());
        let events = item.take_domain_events();
        repo.update_stock_with_movement(&item, None, &events).await
    }
}
