use chrono::{DateTime, Utc};
use modular_monolith_common::domain::iso_utc;
use rust_decimal::Decimal;
use serde::{Deserialize, Serialize};
use uuid::Uuid;

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ProductPublishedIntegrationEvent {
    pub id: Uuid,
    #[serde(with = "iso_utc")]
    pub occurred_on_utc: DateTime<Utc>,
    pub product_id: Uuid,
    pub sku: String,
    pub name: String,
    #[serde(with = "rust_decimal::serde::arbitrary_precision")]
    pub unit_price: Decimal,
    pub currency: String,
}

impl_integration_event!(
    ProductPublishedIntegrationEvent,
    "ProductPublishedIntegrationEvent"
);
