use chrono::{DateTime, Utc};
use modular_monolith_common::domain::iso_utc;
use serde::{Deserialize, Serialize};
use uuid::Uuid;

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct LowStockDetectedIntegrationEvent {
    pub id: Uuid,
    #[serde(with = "iso_utc")]
    pub occurred_on_utc: DateTime<Utc>,
    pub product_id: Uuid,
    pub sku: String,
    pub product_name: String,
    pub available_quantity: i32,
    pub reorder_threshold: i32,
}

impl_integration_event!(
    LowStockDetectedIntegrationEvent,
    "LowStockDetectedIntegrationEvent"
);
