use std::sync::Arc;

use async_trait::async_trait;
use chrono::{DateTime, Utc};
use orbit_common_domain::{AppError, OrbitResult};
use orbit_common_infrastructure::ModuleOutboxDispatcher;
use orbit_shipments_application::ShipmentsModuleApi;
use orbit_shipments_domain::{ShipmentDeliveredDomainEvent, ShipmentDispatchedDomainEvent};
use uuid::Uuid;

pub(crate) struct ShipmentsOutboxDispatcher {
    pub(crate) api: Arc<ShipmentsModuleApi>,
}

#[async_trait]
impl ModuleOutboxDispatcher for ShipmentsOutboxDispatcher {
    fn handlers_for(&self, event_type: &str) -> Vec<&'static str> {
        match event_type {
            ShipmentDispatchedDomainEvent::EVENT_TYPE => {
                vec!["ShipmentDispatchedDomainEventHandler"]
            }
            ShipmentDeliveredDomainEvent::EVENT_TYPE => {
                vec!["ShipmentDeliveredDomainEventHandler"]
            }
            _ => Vec::new(),
        }
    }

    async fn dispatch(
        &self,
        handler_name: &str,
        event_id: Uuid,
        _event_type: &str,
        occurred_on_utc: DateTime<Utc>,
        content: &serde_json::Value,
    ) -> OrbitResult<()> {
        match handler_name {
            "ShipmentDispatchedDomainEventHandler" => {
                let ev: ShipmentDispatchedDomainEvent = serde_json::from_value(content.clone())
                    .map_err(|e| AppError::failure("Outbox.Deserialize", e.to_string()))?;
                self.api
                    .on_shipment_dispatched_domain_event(event_id, occurred_on_utc, ev)
                    .await
            }
            "ShipmentDeliveredDomainEventHandler" => {
                let ev: ShipmentDeliveredDomainEvent = serde_json::from_value(content.clone())
                    .map_err(|e| AppError::failure("Outbox.Deserialize", e.to_string()))?;
                self.api
                    .on_shipment_delivered_domain_event(event_id, occurred_on_utc, ev)
                    .await
            }
            _ => Ok(()),
        }
    }
}
