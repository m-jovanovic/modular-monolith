use orbit_common_application::DateTimeProvider;
use orbit_common_domain::OrbitResult;
use uuid::Uuid;

use crate::abstractions::OrdersRepository;

pub struct MarkOrderDeliveredHandler;

impl MarkOrderDeliveredHandler {
    pub async fn handle(
        repo: &dyn OrdersRepository,
        clock: &dyn DateTimeProvider,
        order_id: Uuid,
    ) -> OrbitResult<()> {
        let Some(mut order) = repo.get_order_by_id(order_id).await? else {
            return Ok(());
        };
        order.mark_delivered(clock.utc_now());
        let events = order.take_domain_events();
        repo.update_order(&order, &events).await
    }
}
