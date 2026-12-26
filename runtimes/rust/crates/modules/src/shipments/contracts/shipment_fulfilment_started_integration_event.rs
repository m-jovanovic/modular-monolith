use chrono::{DateTime, Utc};
use modular_monolith_common::domain::iso_utc;
use serde::{Deserialize, Serialize};
use uuid::Uuid;

/// Tells Orders the warehouse started work on a shipment, so its order can no longer be cancelled.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ShipmentFulfilmentStartedIntegrationEvent {
    pub id: Uuid,
    #[serde(with = "iso_utc")]
    pub occurred_on_utc: DateTime<Utc>,
    pub shipment_id: Uuid,
    pub shipment_number: String,
    pub order_id: Uuid,
}

impl_integration_event!(
    ShipmentFulfilmentStartedIntegrationEvent,
    "ShipmentFulfilmentStartedIntegrationEvent"
);
