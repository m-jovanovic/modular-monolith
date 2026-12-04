use orbit_common_domain::OrbitResult;
use uuid::Uuid;

use crate::abstractions::InventoryReadRepository;

use super::StockMovementResponse;

pub struct GetStockMovementsHandler;

impl GetStockMovementsHandler {
    pub async fn handle(
        read_repo: &dyn InventoryReadRepository,
        product_id: Option<Uuid>,
        limit: i32,
    ) -> OrbitResult<Vec<StockMovementResponse>> {
        let clamped = limit.clamp(1, 200);
        read_repo.get_stock_movements(product_id, clamped).await
    }
}
