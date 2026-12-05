use crate::orders::database::OrdersDb;
use crate::shipments::contracts::ShipmentDispatchedIntegrationEvent;
use modular_monolith_common_application::DateTimeProvider;
use modular_monolith_common_domain::AppResult;
use uuid::Uuid;

pub struct MarkOrderShippedHandler;

impl MarkOrderShippedHandler {
    pub async fn handle(
        db: &OrdersDb,
        clock: &dyn DateTimeProvider,
        order_id: Uuid,
        carrier: &str,
        tracking_code: &str,
    ) -> AppResult<()> {
        let Some(mut order) = db.get_order_by_id(order_id).await? else {
            return Ok(());
        };
        order.mark_shipped(carrier, tracking_code, clock.utc_now());
        let events = order.take_domain_events();
        db.update_order(&order, &events).await
    }
}

pub struct ShipmentDispatchedIntegrationEventHandler;

impl ShipmentDispatchedIntegrationEventHandler {
    pub async fn handle(
        db: &OrdersDb,
        clock: &dyn DateTimeProvider,
        ev: ShipmentDispatchedIntegrationEvent,
    ) -> AppResult<()> {
        MarkOrderShippedHandler::handle(db, clock, ev.order_id, &ev.carrier, &ev.tracking_code)
            .await
    }
}
