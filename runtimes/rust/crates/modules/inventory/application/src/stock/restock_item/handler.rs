use orbit_common_application::{DateTimeProvider, Validator};
use orbit_common_domain::OrbitResult;
use orbit_inventory_domain::InventoryErrors;

use crate::abstractions::InventoryRepository;

use super::RestockItemCommand;

pub struct RestockItemHandler;

impl RestockItemHandler {
    pub async fn handle(
        repo: &dyn InventoryRepository,
        clock: &dyn DateTimeProvider,
        cmd: RestockItemCommand,
    ) -> OrbitResult<()> {
        let mut v = Validator::new();
        v.not_nil_uuid(cmd.product_id, "ProductId");
        v.check(
            cmd.quantity > 0,
            "Quantity.GreaterThanZero",
            "'Quantity' must be greater than zero.",
        );
        v.max_len(&cmd.reference, 250, "Reference");
        v.finish()?;

        let Some(mut item) = repo.get_by_product_id(cmd.product_id).await? else {
            return Err(InventoryErrors::stock_item_not_found(cmd.product_id));
        };
        let movement = item.restock(cmd.quantity, &cmd.reference, clock.utc_now())?;
        let events = item.take_domain_events();
        repo.update_stock_with_movement(&item, Some(&movement), &events)
            .await
    }
}
