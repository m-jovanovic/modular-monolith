use crate::orders::database::OrdersDb;
use crate::shipments::contracts::ShipmentDeliveredIntegrationEvent;
use orbit_common_application::DateTimeProvider;
use orbit_common_domain::OrbitResult;
use uuid::Uuid;

pub struct MarkOrderDeliveredHandler;

impl MarkOrderDeliveredHandler {
    pub async fn handle(
        db: &OrdersDb,
        clock: &dyn DateTimeProvider,
        order_id: Uuid,
    ) -> OrbitResult<()> {
        let Some(mut order) = db.get_order_by_id(order_id).await? else {
            return Ok(());
        };
        order.mark_delivered(clock.utc_now());
        let events = order.take_domain_events();
        db.update_order(&order, &events).await
    }
}

pub struct ShipmentDeliveredIntegrationEventHandler;

impl ShipmentDeliveredIntegrationEventHandler {
    pub async fn handle(
        db: &OrdersDb,
        clock: &dyn DateTimeProvider,
        ev: ShipmentDeliveredIntegrationEvent,
    ) -> OrbitResult<()> {
        MarkOrderDeliveredHandler::handle(db, clock, ev.order_id).await
    }
}
