use orbit_common_domain::OrbitResult;

use crate::abstractions::InventoryReadRepository;

use super::StockItemResponse;

pub struct GetStockItemsHandler;

impl GetStockItemsHandler {
    pub async fn handle(
        read_repo: &dyn InventoryReadRepository,
        low_stock_only: bool,
    ) -> OrbitResult<Vec<StockItemResponse>> {
        read_repo.get_stock_items(low_stock_only).await
    }
}
