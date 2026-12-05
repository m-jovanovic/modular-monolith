use crate::inventory::contracts::OrderStockReservedIntegrationEvent;
use crate::orders::database::OrdersDb;
use orbit_common_application::DateTimeProvider;
use orbit_common_domain::OrbitResult;
use uuid::Uuid;

pub struct ConfirmOrderStockHandler;

impl ConfirmOrderStockHandler {
    pub async fn handle(
        db: &OrdersDb,
        clock: &dyn DateTimeProvider,
        order_id: Uuid,
    ) -> OrbitResult<()> {
        let Some(mut order) = db.get_order_by_id(order_id).await? else {
            return Ok(());
        };
        order.confirm_stock(clock.utc_now());
        let events = order.take_domain_events();
        db.update_order(&order, &events).await
    }
}

pub struct OrderStockReservedIntegrationEventHandler;

impl OrderStockReservedIntegrationEventHandler {
    pub async fn handle(
        db: &OrdersDb,
        clock: &dyn DateTimeProvider,
        ev: OrderStockReservedIntegrationEvent,
    ) -> OrbitResult<()> {
        ConfirmOrderStockHandler::handle(db, clock, ev.order_id).await
    }
}
