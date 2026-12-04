use chrono::{DateTime, Utc};
use orbit_common_application::{publish_integration_event, EventBus};
use orbit_common_domain::OrbitResult;
use orbit_shipments_domain::ShipmentDispatchedDomainEvent;
use orbit_shipments_integration_events::ShipmentDispatchedIntegrationEvent;
use uuid::Uuid;

pub struct ShipmentDispatchedDomainEventHandler;

impl ShipmentDispatchedDomainEventHandler {
    pub async fn handle(
        event_bus: &dyn EventBus,
        event_id: Uuid,
        occurred_on_utc: DateTime<Utc>,
        ev: ShipmentDispatchedDomainEvent,
    ) -> OrbitResult<()> {
        publish_integration_event(
            event_bus,
            &ShipmentDispatchedIntegrationEvent {
                id: event_id,
                occurred_on_utc,
                shipment_id: ev.shipment_id,
                shipment_number: ev.shipment_number,
                order_id: ev.order_id,
                carrier: ev.carrier,
                tracking_code: ev.tracking_code,
            },
        )
        .await
    }
}
