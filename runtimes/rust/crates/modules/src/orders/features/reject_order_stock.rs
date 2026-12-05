use crate::inventory::contracts::OrderStockRejectedIntegrationEvent;
use crate::orders::database::OrdersDb;
use modular_monolith_common_application::DateTimeProvider;
use modular_monolith_common_domain::AppResult;
use uuid::Uuid;

pub struct RejectOrderStockHandler;

impl RejectOrderStockHandler {
    pub async fn handle(
        db: &OrdersDb,
        clock: &dyn DateTimeProvider,
        order_id: Uuid,
        reason: &str,
    ) -> AppResult<()> {
        let Some(mut order) = db.get_order_by_id(order_id).await? else {
            return Ok(());
        };
        order.reject_no_stock(reason, clock.utc_now());
        let events = order.take_domain_events();
        db.update_order(&order, &events).await
    }
}

pub struct OrderStockRejectedIntegrationEventHandler;

impl OrderStockRejectedIntegrationEventHandler {
    pub async fn handle(
        db: &OrdersDb,
        clock: &dyn DateTimeProvider,
        ev: OrderStockRejectedIntegrationEvent,
    ) -> AppResult<()> {
        RejectOrderStockHandler::handle(db, clock, ev.order_id, &ev.reason).await
    }
}
