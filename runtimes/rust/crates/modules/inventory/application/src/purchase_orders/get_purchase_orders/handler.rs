use super::PurchaseOrderResponse;
use crate::abstractions::InventoryReadRepository;
use orbit_common_domain::OrbitResult;

pub async fn handle(repo: &dyn InventoryReadRepository) -> OrbitResult<Vec<PurchaseOrderResponse>> {
    repo.get_purchase_orders().await
}
