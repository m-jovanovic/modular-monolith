use crate::orders::database::OrdersDb;
use crate::shipments::contracts::OrderCancellationAcceptedIntegrationEvent;
use modular_monolith_common::domain::AppResult;
use modular_monolith_common::kernel::Clock;
use uuid::Uuid;

pub struct ConfirmOrderCancellationHandler;

impl ConfirmOrderCancellationHandler {
    pub async fn handle(db: &OrdersDb, clock: &Clock, order_id: Uuid) -> AppResult<()> {
        db.apply_saga_change(order_id, |order| {
            order.confirm_cancellation(clock.utc_now());
        })
        .await
    }
}

pub struct OrderCancellationAcceptedIntegrationEventHandler;

impl OrderCancellationAcceptedIntegrationEventHandler {
    pub async fn handle(
        db: &OrdersDb,
        clock: &Clock,
        ev: OrderCancellationAcceptedIntegrationEvent,
    ) -> AppResult<()> {
        ConfirmOrderCancellationHandler::handle(db, clock, ev.order_id).await
    }
}
