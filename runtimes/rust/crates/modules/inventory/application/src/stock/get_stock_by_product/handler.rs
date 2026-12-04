use orbit_common_domain::OrbitResult;
use orbit_inventory_domain::InventoryErrors;
use uuid::Uuid;

use crate::abstractions::InventoryReadRepository;
use crate::stock::get_stock_items::StockItemResponse;

pub struct GetStockByProductHandler;

impl GetStockByProductHandler {
    pub async fn handle(
        read_repo: &dyn InventoryReadRepository,
        product_id: Uuid,
    ) -> OrbitResult<StockItemResponse> {
        read_repo
            .get_stock_by_product(product_id)
            .await?
            .ok_or_else(|| InventoryErrors::stock_item_not_found(product_id))
    }
}
