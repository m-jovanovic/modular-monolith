use chrono::{DateTime, Utc};
use modular_monolith_common::domain::iso_utc;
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

impl_integration_event!(
    OrderCancellationAcceptedIntegrationEvent,
    "OrderCancellationAcceptedIntegrationEvent"
);
