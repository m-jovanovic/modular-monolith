use orbit_common_application::DateTimeProvider;
use orbit_common_domain::OrbitResult;
use orbit_inventory_domain::StockItem;
use uuid::Uuid;

use crate::abstractions::InventoryRepository;

pub struct ProvisionStockItemHandler;

impl ProvisionStockItemHandler {
    pub async fn handle(
        repo: &dyn InventoryRepository,
        clock: &dyn DateTimeProvider,
        product_id: Uuid,
        sku: &str,
        product_name: &str,
        initial_quantity: i32,
        reorder_threshold: i32,
    ) -> OrbitResult<()> {
        if repo.get_by_product_id(product_id).await?.is_some() {
            return Ok(());
        }
        let (item, movement) = StockItem::provision(
            product_id,
            sku,
            product_name,
            initial_quantity,
            reorder_threshold,
            clock.utc_now(),
        );
        repo.insert_provisioned_stock(&item, movement.as_ref()).await
    }
}
