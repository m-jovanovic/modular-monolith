use crate::abstractions::PurchaseOrderRepository;
use orbit_common_application::DateTimeProvider;
use orbit_common_domain::OrbitResult;
use orbit_inventory_domain::PurchaseReceipt;
use uuid::Uuid;

pub async fn handle(
    repo: &dyn PurchaseOrderRepository,
    clock: &dyn DateTimeProvider,
    id: Uuid,
    quantity: i32,
    reference: &str,
) -> OrbitResult<()> {
    let receipt = PurchaseReceipt::new(reference, quantity)?;
    repo.receive_order(id, &receipt, clock.utc_now()).await
}
