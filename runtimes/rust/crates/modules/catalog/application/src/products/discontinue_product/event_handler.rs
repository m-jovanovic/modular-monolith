use chrono::{DateTime, Utc};
use orbit_catalog_domain::ProductDiscontinuedDomainEvent;
use orbit_catalog_integration_events::ProductDiscontinuedIntegrationEvent;
use orbit_common_application::{publish_integration_event, EventBus};
use orbit_common_domain::OrbitResult;
use uuid::Uuid;

pub struct ProductDiscontinuedDomainEventHandler;

impl ProductDiscontinuedDomainEventHandler {
    pub async fn handle(
        event_bus: &dyn EventBus,
        event_id: Uuid,
        occurred_on_utc: DateTime<Utc>,
        ev: ProductDiscontinuedDomainEvent,
    ) -> OrbitResult<()> {
        publish_integration_event(
            event_bus,
            &ProductDiscontinuedIntegrationEvent {
                id: event_id,
                occurred_on_utc,
                product_id: ev.product_id,
                sku: ev.sku,
            },
        )
        .await
    }
}
