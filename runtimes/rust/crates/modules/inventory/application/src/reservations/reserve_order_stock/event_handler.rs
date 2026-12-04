use orbit_common_application::DateTimeProvider;
use orbit_common_domain::OrbitResult;
use orbit_orders_integration_events::OrderPlacedIntegrationEvent;

use crate::abstractions::InventoryRepository;

use super::{ReserveOrderStockCommand, ReserveOrderStockHandler, ReserveOrderStockLine};

pub struct OrderPlacedIntegrationEventHandler;

impl OrderPlacedIntegrationEventHandler {
    pub async fn handle(
        repo: &dyn InventoryRepository,
        clock: &dyn DateTimeProvider,
        ev: OrderPlacedIntegrationEvent,
    ) -> OrbitResult<()> {
        let lines = ev
            .items
            .into_iter()
            .map(|i| ReserveOrderStockLine {
                product_id: i.product_id,
                sku: i.sku,
                product_name: i.product_name,
                quantity: i.quantity,
            })
            .collect();
        ReserveOrderStockHandler::handle(
            repo,
            clock,
            ReserveOrderStockCommand {
                order_id: ev.order_id,
                customer_id: Some(ev.customer_id),
                order_number: ev.order_number,
                recipient_name: ev.recipient_name.unwrap_or(ev.customer_name),
                shipping_street: ev.shipping_street,
                shipping_city: ev.shipping_city,
                shipping_country: ev.shipping_country,
                shipping_postal_code: ev.shipping_postal_code,
                lines,
            },
        )
        .await
    }
}
