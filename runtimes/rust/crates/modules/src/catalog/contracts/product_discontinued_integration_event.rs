use chrono::{DateTime, Utc};
use modular_monolith_common::domain::iso_utc;
use serde::{Deserialize, Serialize};
use uuid::Uuid;

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ProductDiscontinuedIntegrationEvent {
    pub id: Uuid,
    #[serde(with = "iso_utc")]
    pub occurred_on_utc: DateTime<Utc>,
    pub product_id: Uuid,
    pub sku: String,
}

impl_integration_event!(
    ProductDiscontinuedIntegrationEvent,
    "ProductDiscontinuedIntegrationEvent"
);
