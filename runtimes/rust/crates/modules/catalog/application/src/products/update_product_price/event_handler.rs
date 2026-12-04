use chrono::{DateTime, Utc};
use orbit_catalog_domain::ProductPriceUpdatedDomainEvent;
use orbit_catalog_integration_events::ProductPriceUpdatedIntegrationEvent;
use orbit_common_application::{publish_integration_event, EventBus};
use orbit_common_domain::OrbitResult;
use uuid::Uuid;

pub struct ProductPriceUpdatedDomainEventHandler;

impl ProductPriceUpdatedDomainEventHandler {
    pub async fn handle(
        event_bus: &dyn EventBus,
        event_id: Uuid,
        occurred_on_utc: DateTime<Utc>,
        ev: ProductPriceUpdatedDomainEvent,
    ) -> OrbitResult<()> {
        publish_integration_event(
            event_bus,
            &ProductPriceUpdatedIntegrationEvent {
                id: event_id,
                occurred_on_utc,
                product_id: ev.product_id,
                sku: ev.sku,
                previous_unit_price: ev.previous_unit_price,
                new_unit_price: ev.new_unit_price,
                currency: ev.currency,
            },
        )
        .await
    }
}
