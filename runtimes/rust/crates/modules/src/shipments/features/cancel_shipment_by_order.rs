use crate::orders::contracts::OrderCancelledIntegrationEvent;
use crate::shipments::database::ShipmentsDb;
use modular_monolith_common_application::DateTimeProvider;
use modular_monolith_common_domain::AppResult;
use uuid::Uuid;

pub struct CancelShipmentByOrderHandler;

impl CancelShipmentByOrderHandler {
    pub async fn handle(
        db: &ShipmentsDb,
        clock: &dyn DateTimeProvider,
        order_id: Uuid,
    ) -> AppResult<()> {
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
    ) -> AppResult<()> {
        CancelShipmentByOrderHandler::handle(db, clock, ev.order_id).await
    }
}
