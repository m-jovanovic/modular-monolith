use chrono::{DateTime, Utc};
use orbit_common_application::{publish_integration_event, EventBus};
use orbit_common_domain::OrbitResult;
use orbit_orders_domain::OrderPlacedDomainEvent;
use orbit_orders_integration_events::{OrderLineItemContract, OrderPlacedIntegrationEvent};
use uuid::Uuid;

pub struct OrderPlacedDomainEventHandler;

impl OrderPlacedDomainEventHandler {
    pub async fn handle(
        event_bus: &dyn EventBus,
        event_id: Uuid,
        occurred_on_utc: DateTime<Utc>,
        ev: OrderPlacedDomainEvent,
    ) -> OrbitResult<()> {
        let items = ev
            .items
            .into_iter()
            .map(|i| OrderLineItemContract {
                product_id: i.product_id,
                sku: i.sku,
                product_name: i.product_name,
                quantity: i.quantity,
                unit_price: i.unit_price,
            })
            .collect();
        publish_integration_event(
            event_bus,
            &OrderPlacedIntegrationEvent {
                id: event_id,
                occurred_on_utc,
                order_id: ev.order_id,
                order_number: ev.order_number,
                customer_id: ev.customer_id,
                customer_name: ev.customer_name,
                recipient_name: ev.recipient_name,
                customer_email: ev.customer_email,
                shipping_street: ev.shipping_street,
                shipping_city: ev.shipping_city,
                shipping_country: ev.shipping_country,
                shipping_postal_code: ev.shipping_postal_code,
                items,
            },
        )
        .await
    }
}
