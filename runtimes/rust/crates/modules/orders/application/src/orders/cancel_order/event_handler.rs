use chrono::{DateTime, Utc};
use orbit_common_application::{publish_integration_event, EventBus};
use orbit_common_domain::OrbitResult;
use orbit_orders_domain::OrderCancelledDomainEvent;
use orbit_orders_integration_events::OrderCancelledIntegrationEvent;
use uuid::Uuid;

pub struct OrderCancelledDomainEventHandler;

impl OrderCancelledDomainEventHandler {
    pub async fn handle(
        event_bus: &dyn EventBus,
        event_id: Uuid,
        occurred_on_utc: DateTime<Utc>,
        ev: OrderCancelledDomainEvent,
    ) -> OrbitResult<()> {
        publish_integration_event(
            event_bus,
            &OrderCancelledIntegrationEvent {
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
