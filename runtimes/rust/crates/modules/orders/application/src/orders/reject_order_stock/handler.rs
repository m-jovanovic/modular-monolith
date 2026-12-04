use orbit_common_application::DateTimeProvider;
use orbit_common_domain::OrbitResult;
use uuid::Uuid;

use crate::abstractions::OrdersRepository;

pub struct RejectOrderStockHandler;

impl RejectOrderStockHandler {
    pub async fn handle(
        repo: &dyn OrdersRepository,
        clock: &dyn DateTimeProvider,
        order_id: Uuid,
        reason: &str,
    ) -> OrbitResult<()> {
        let Some(mut order) = repo.get_order_by_id(order_id).await? else {
            return Ok(());
        };
        order.reject_no_stock(reason, clock.utc_now());
        let events = order.take_domain_events();
        repo.update_order(&order, &events).await
    }
}
