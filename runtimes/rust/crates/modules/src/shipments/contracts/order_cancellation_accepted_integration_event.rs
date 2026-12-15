use chrono::{DateTime, Utc};
use modular_monolith_common::domain::iso_utc;
use modular_monolith_common::event_bus::IntegrationEvent;
use serde::{Deserialize, Serialize};
use uuid::Uuid;

/// Shipments accepted an order's cancellation: its shipment had not been picked (or did not exist
/// yet), and none will be. Orders completes the cancellation and Inventory releases the reserved
/// stock only on this event.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct OrderCancellationAcceptedIntegrationEvent {
    pub id: Uuid,
    #[serde(with = "iso_utc")]
    pub occurred_on_utc: DateTime<Utc>,
    pub order_id: Uuid,
    pub order_number: String,
}

impl IntegrationEvent for OrderCancellationAcceptedIntegrationEvent {
    const EVENT_TYPE_NAME: &'static str = "OrderCancellationAcceptedIntegrationEvent";

    fn event_id(&self) -> Uuid {
        self.id
    }

    fn occurred_on_utc(&self) -> DateTime<Utc> {
        self.occurred_on_utc
    }
}
