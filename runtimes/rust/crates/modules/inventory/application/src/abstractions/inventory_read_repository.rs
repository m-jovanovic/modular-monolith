use async_trait::async_trait;
use orbit_common_domain::OrbitResult;
use uuid::Uuid;

use crate::movements::get_stock_movements::StockMovementResponse;
use crate::stock::get_stock_items::StockItemResponse;

#[async_trait]
pub trait InventoryReadRepository: Send + Sync {
    async fn get_purchase_orders(&self) -> OrbitResult<Vec<crate::PurchaseOrderResponse>>;
    async fn get_stock_items(&self, low_stock_only: bool) -> OrbitResult<Vec<StockItemResponse>>;
    async fn get_stock_by_product(
        &self,
        product_id: Uuid,
    ) -> OrbitResult<Option<StockItemResponse>>;
    async fn get_stock_movements(
        &self,
        product_id: Option<Uuid>,
        limit: i32,
    ) -> OrbitResult<Vec<StockMovementResponse>>;
}
