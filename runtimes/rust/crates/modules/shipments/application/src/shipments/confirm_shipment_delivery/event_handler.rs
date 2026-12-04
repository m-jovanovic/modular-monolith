use chrono::{DateTime, Utc};
use orbit_common_application::{publish_integration_event, EventBus};
use orbit_common_domain::OrbitResult;
use orbit_shipments_domain::ShipmentDeliveredDomainEvent;
use orbit_shipments_integration_events::ShipmentDeliveredIntegrationEvent;
use uuid::Uuid;

pub struct ShipmentDeliveredDomainEventHandler;

impl ShipmentDeliveredDomainEventHandler {
    pub async fn handle(
        event_bus: &dyn EventBus,
        event_id: Uuid,
        occurred_on_utc: DateTime<Utc>,
        ev: ShipmentDeliveredDomainEvent,
    ) -> OrbitResult<()> {
        publish_integration_event(
            event_bus,
            &ShipmentDeliveredIntegrationEvent {
                id: event_id,
                occurred_on_utc,
                shipment_id: ev.shipment_id,
                shipment_number: ev.shipment_number,
                order_id: ev.order_id,
                delivered_at_utc: ev.delivered_at_utc,
            },
        )
        .await
    }
}
