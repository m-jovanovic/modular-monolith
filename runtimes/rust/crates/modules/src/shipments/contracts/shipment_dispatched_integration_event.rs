use chrono::{DateTime, Utc};
use modular_monolith_common::domain::iso_utc;
use serde::{Deserialize, Serialize};
use uuid::Uuid;

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ShipmentDispatchedIntegrationEvent {
    pub id: Uuid,
    #[serde(with = "iso_utc")]
    pub occurred_on_utc: DateTime<Utc>,
    pub shipment_id: Uuid,
    pub shipment_number: String,
    pub order_id: Uuid,
    pub carrier: String,
    pub tracking_code: String,
}

impl_integration_event!(
    ShipmentDispatchedIntegrationEvent,
    "ShipmentDispatchedIntegrationEvent"
);
