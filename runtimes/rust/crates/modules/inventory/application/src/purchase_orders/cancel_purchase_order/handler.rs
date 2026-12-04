use crate::abstractions::PurchaseOrderRepository;
use orbit_common_application::DateTimeProvider;
use orbit_common_domain::OrbitResult;
use uuid::Uuid;

pub async fn handle(
    repo: &dyn PurchaseOrderRepository,
    clock: &dyn DateTimeProvider,
    id: Uuid,
) -> OrbitResult<()> {
    repo.cancel_order(id, clock.utc_now()).await
}
