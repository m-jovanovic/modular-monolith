use orbit_common_application::{DateTimeProvider, Validator};
use orbit_common_domain::OrbitResult;
use orbit_inventory_domain::InventoryErrors;

use crate::abstractions::InventoryRepository;

use super::AdjustStockCommand;

pub struct AdjustStockHandler;

impl AdjustStockHandler {
    pub async fn handle(
        repo: &dyn InventoryRepository,
        clock: &dyn DateTimeProvider,
        cmd: AdjustStockCommand,
    ) -> OrbitResult<()> {
        let mut v = Validator::new();
        v.not_nil_uuid(cmd.product_id, "ProductId");
        v.not_empty(&cmd.reason, "Reason");
        v.max_len(&cmd.reason, 250, "Reason");
        v.finish()?;

        let Some(mut item) = repo.get_by_product_id(cmd.product_id).await? else {
            return Err(InventoryErrors::stock_item_not_found(cmd.product_id));
        };
        let movement = item.adjust(
            cmd.quantity_delta,
            cmd.reorder_threshold,
            &cmd.reason,
            clock.utc_now(),
        )?;
        let events = item.take_domain_events();
        repo.update_stock_with_movement(&item, Some(&movement), &events)
            .await
    }
}
