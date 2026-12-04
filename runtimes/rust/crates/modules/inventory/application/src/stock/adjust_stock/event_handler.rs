use chrono::{DateTime, Utc};
use orbit_common_application::{publish_integration_event, EventBus};
use orbit_common_domain::OrbitResult;
use orbit_inventory_domain::LowStockDetectedDomainEvent;
use orbit_inventory_integration_events::LowStockDetectedIntegrationEvent;
use uuid::Uuid;

pub struct LowStockDetectedDomainEventHandler;

impl LowStockDetectedDomainEventHandler {
    pub async fn handle(
        event_bus: &dyn EventBus,
        event_id: Uuid,
        occurred_on_utc: DateTime<Utc>,
        ev: LowStockDetectedDomainEvent,
    ) -> OrbitResult<()> {
        publish_integration_event(
            event_bus,
            &LowStockDetectedIntegrationEvent {
                id: event_id,
                occurred_on_utc,
                product_id: ev.product_id,
                sku: ev.sku,
                product_name: ev.product_name,
                available_quantity: ev.available_quantity,
                reorder_threshold: ev.reorder_threshold,
            },
        )
        .await
    }
}
