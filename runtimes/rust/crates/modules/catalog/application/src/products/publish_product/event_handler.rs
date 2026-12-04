use chrono::{DateTime, Utc};
use orbit_catalog_domain::ProductPublishedDomainEvent;
use orbit_catalog_integration_events::ProductPublishedIntegrationEvent;
use orbit_common_application::{publish_integration_event, EventBus};
use orbit_common_domain::OrbitResult;
use uuid::Uuid;

pub struct ProductPublishedDomainEventHandler;

impl ProductPublishedDomainEventHandler {
    pub async fn handle(
        event_bus: &dyn EventBus,
        event_id: Uuid,
        occurred_on_utc: DateTime<Utc>,
        ev: ProductPublishedDomainEvent,
    ) -> OrbitResult<()> {
        publish_integration_event(
            event_bus,
            &ProductPublishedIntegrationEvent {
                id: event_id,
                occurred_on_utc,
                product_id: ev.product_id,
                sku: ev.sku,
                name: ev.name,
                unit_price: ev.unit_price,
                currency: ev.currency,
                initial_stock_quantity: ev.initial_stock_quantity,
                reorder_threshold: ev.reorder_threshold,
            },
        )
        .await
    }
}
