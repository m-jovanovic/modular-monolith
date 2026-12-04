use chrono::{DateTime, Utc};
use orbit_common_application::{publish_integration_event, EventBus};
use orbit_common_domain::OrbitResult;
use orbit_inventory_domain::{OrderStockRejectedDomainEvent, OrderStockReservedDomainEvent};
use orbit_inventory_integration_events::{
    OrderStockRejectedIntegrationEvent, OrderStockReservedIntegrationEvent,
    ReservedOrderLineContract,
};
use uuid::Uuid;

pub struct OrderStockReservedDomainEventHandler;

impl OrderStockReservedDomainEventHandler {
    pub async fn handle(
        event_bus: &dyn EventBus,
        event_id: Uuid,
        occurred_on_utc: DateTime<Utc>,
        ev: OrderStockReservedDomainEvent,
    ) -> OrbitResult<()> {
        let lines = ev
            .reserved_items
            .into_iter()
            .map(|i| ReservedOrderLineContract {
                product_id: i.product_id,
                sku: i.sku,
                product_name: i.product_name,
                quantity: i.quantity,
            })
            .collect();
        publish_integration_event(
            event_bus,
            &OrderStockReservedIntegrationEvent {
                id: event_id,
                occurred_on_utc,
                order_id: ev.order_id,
                customer_id: ev.customer_id,
                order_number: ev.order_number,
                recipient_name: ev.recipient_name,
                shipping_street: ev.shipping_street,
                shipping_city: ev.shipping_city,
                shipping_country: ev.shipping_country,
                shipping_postal_code: ev.shipping_postal_code,
                reserved_items: lines,
            },
        )
        .await
    }
}

pub struct OrderStockRejectedDomainEventHandler;

impl OrderStockRejectedDomainEventHandler {
    pub async fn handle(
        event_bus: &dyn EventBus,
        event_id: Uuid,
        occurred_on_utc: DateTime<Utc>,
        ev: OrderStockRejectedDomainEvent,
    ) -> OrbitResult<()> {
        publish_integration_event(
            event_bus,
            &OrderStockRejectedIntegrationEvent {
                id: event_id,
                occurred_on_utc,
                order_id: ev.order_id,
                order_number: ev.order_number,
                reason: ev.reason,
            },
        )
        .await
    }
}
