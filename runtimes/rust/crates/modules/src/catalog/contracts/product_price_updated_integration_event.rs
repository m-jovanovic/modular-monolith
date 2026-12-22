use chrono::{DateTime, Utc};
use modular_monolith_common::domain::iso_utc;
use modular_monolith_common::event_bus::IntegrationEvent;
use rust_decimal::Decimal;
use serde::{Deserialize, Serialize};
use uuid::Uuid;

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ProductPriceUpdatedIntegrationEvent {
    pub id: Uuid,
    #[serde(with = "iso_utc")]
    pub occurred_on_utc: DateTime<Utc>,
    pub product_id: Uuid,
    pub sku: String,
    #[serde(with = "rust_decimal::serde::arbitrary_precision")]
    pub previous_unit_price: Decimal,
    #[serde(with = "rust_decimal::serde::arbitrary_precision")]
    pub new_unit_price: Decimal,
    pub currency: String,
}

impl IntegrationEvent for ProductPriceUpdatedIntegrationEvent {
    const EVENT_TYPE_NAME: &'static str = "ProductPriceUpdatedIntegrationEvent";

    fn event_id(&self) -> Uuid {
        self.id
    }

    fn occurred_on_utc(&self) -> DateTime<Utc> {
        self.occurred_on_utc
    }
}
