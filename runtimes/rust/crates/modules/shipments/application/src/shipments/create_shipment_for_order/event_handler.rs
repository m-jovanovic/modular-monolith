use orbit_common_application::DateTimeProvider;
use orbit_common_domain::OrbitResult;
use orbit_inventory_integration_events::OrderStockReservedIntegrationEvent;
use orbit_shipments_domain::ShipmentItemInput;

use crate::abstractions::ShipmentsRepository;

use super::{CreateShipmentForOrderCommand, CreateShipmentForOrderHandler};

pub struct OrderStockReservedIntegrationEventHandler;

impl OrderStockReservedIntegrationEventHandler {
    pub async fn handle(
        repo: &dyn ShipmentsRepository,
        clock: &dyn DateTimeProvider,
        ev: OrderStockReservedIntegrationEvent,
    ) -> OrbitResult<()> {
        let items = ev
            .reserved_items
            .into_iter()
            .map(|i| ShipmentItemInput {
                product_id: i.product_id,
                sku: i.sku,
                product_name: i.product_name,
                quantity: i.quantity,
            })
            .collect();
        CreateShipmentForOrderHandler::handle(
            repo,
            clock,
            CreateShipmentForOrderCommand {
                order_id: ev.order_id,
                customer_id: ev.customer_id,
                order_number: ev.order_number,
                recipient_name: ev.recipient_name,
                shipping_street: ev.shipping_street,
                shipping_city: ev.shipping_city,
                shipping_country: ev.shipping_country,
                shipping_postal_code: ev.shipping_postal_code,
                items,
            },
        )
        .await
        .map(|_| ())
    }
}
