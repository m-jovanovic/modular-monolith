use crate::abstractions::PurchaseOrderRepository;
use orbit_common_application::DateTimeProvider;
use orbit_common_domain::OrbitResult;
use orbit_inventory_domain::PurchaseOrder;
use uuid::Uuid;

pub async fn handle(
    repo: &dyn PurchaseOrderRepository,
    clock: &dyn DateTimeProvider,
    product_id: Uuid,
    supplier: &str,
    quantity: i32,
) -> OrbitResult<Uuid> {
    let order = PurchaseOrder::open(product_id, supplier, quantity, clock.utc_now())?;
    repo.insert_order(&order).await?;
    Ok(order.id)
}
