use crate::orders::database::OrdersDb;
use modular_monolith_common::domain::AppResult;
use modular_monolith_common::kernel::Clock;
use uuid::Uuid;

pub struct MarkOrderFulfilmentStartedHandler;

impl MarkOrderFulfilmentStartedHandler {
    pub async fn handle(db: &OrdersDb, clock: &Clock, order_id: Uuid) -> AppResult<()> {
        db.apply_saga_change(order_id, |order| {
            order.mark_fulfilment_started(clock.utc_now())
        })
        .await
    }
}
