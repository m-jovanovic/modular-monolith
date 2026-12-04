use orbit_common_application::{DateTimeProvider, Validator};
use orbit_common_domain::OrbitResult;
use orbit_orders_domain::OrderErrors;
use uuid::Uuid;

use crate::abstractions::OrdersRepository;

pub struct CancelOrderHandler;

impl CancelOrderHandler {
    pub async fn handle(
        repo: &dyn OrdersRepository,
        clock: &dyn DateTimeProvider,
        order_id: Uuid,
        reason: &str,
        owner: Option<Uuid>,
    ) -> OrbitResult<()> {
        let mut v = Validator::new();
        v.not_nil_uuid(order_id, "OrderId");
        v.max_len(reason, 500, "Reason");
        v.finish()?;

        let Some(mut order) = repo.get_order_by_id(order_id).await? else {
            return Err(OrderErrors::not_found(order_id));
        };
        if owner.is_some_and(|id| id != order.customer_id) {
            return Err(OrderErrors::not_found(order_id));
        }
        order.cancel(reason, clock.utc_now())?;
        let events = order.take_domain_events();
        repo.update_order(&order, &events).await
    }
}
