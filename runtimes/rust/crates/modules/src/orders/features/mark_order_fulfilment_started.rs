use crate::orders::database::OrdersDb;
use crate::shipments::contracts::ShipmentFulfilmentStartedIntegrationEvent;
use modular_monolith_common::domain::AppResult;
use modular_monolith_common::kernel::Clock;
use uuid::Uuid;

pub struct MarkOrderFulfilmentStartedHandler;

impl MarkOrderFulfilmentStartedHandler {
    pub async fn handle(db: &OrdersDb, clock: &Clock, order_id: Uuid) -> AppResult<()> {
        db.in_tx(async {
            let Some(mut order) = db.get_order_by_id_for_update(order_id).await? else {
                return Ok(());
            };
            order.mark_fulfilment_started(clock.utc_now());
            let events = order.take_domain_events();
            db.update_order(&order, &events).await
        })
        .await
    }
}

pub struct ShipmentFulfilmentStartedIntegrationEventHandler;

impl ShipmentFulfilmentStartedIntegrationEventHandler {
    pub async fn handle(
        db: &OrdersDb,
        clock: &Clock,
        ev: ShipmentFulfilmentStartedIntegrationEvent,
    ) -> AppResult<()> {
        MarkOrderFulfilmentStartedHandler::handle(db, clock, ev.order_id).await
    }
}
