use crate::orders::contracts::OrderCancelledIntegrationEvent;
use crate::shipments::database::ShipmentsDb;
use orbit_common_application::DateTimeProvider;
use orbit_common_domain::OrbitResult;
use uuid::Uuid;

pub struct CancelShipmentByOrderHandler;

impl CancelShipmentByOrderHandler {
    pub async fn handle(
        db: &ShipmentsDb,
        clock: &dyn DateTimeProvider,
        order_id: Uuid,
    ) -> OrbitResult<()> {
        let Some(mut shipment) = db.get_shipment_by_order(order_id).await? else {
            return Ok(());
        };
        if shipment.cancel_before_dispatch(clock.utc_now()).is_err() {
            // If already dispatched or delivered, keep shipment active and preserve warehouse integrity.
            return Ok(());
        }
        let events = shipment.take_domain_events();
        db.update(&shipment, &events).await
    }
}

pub struct OrderCancelledIntegrationEventHandler;

impl OrderCancelledIntegrationEventHandler {
    pub async fn handle(
        db: &ShipmentsDb,
        clock: &dyn DateTimeProvider,
        ev: OrderCancelledIntegrationEvent,
    ) -> OrbitResult<()> {
        CancelShipmentByOrderHandler::handle(db, clock, ev.order_id).await
    }
}
