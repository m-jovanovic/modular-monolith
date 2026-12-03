use chrono::{DateTime, Utc};
use orbit_common_application::IntegrationEvent;
use orbit_common_domain::iso_utc;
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
    #[serde(with = "rust_decimal::serde::float")]
    pub unit_price: Decimal,
    pub currency: String,
    pub initial_stock_quantity: i32,
    pub reorder_threshold: i32,
}

impl IntegrationEvent for ProductPublishedIntegrationEvent {
    const EVENT_TYPE_NAME: &'static str = "ProductPublishedIntegrationEvent";

    fn event_id(&self) -> Uuid {
        self.id
    }

    fn occurred_on_utc(&self) -> DateTime<Utc> {
        self.occurred_on_utc
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ProductPriceUpdatedIntegrationEvent {
    pub id: Uuid,
    #[serde(with = "iso_utc")]
    pub occurred_on_utc: DateTime<Utc>,
    pub product_id: Uuid,
    pub sku: String,
    #[serde(with = "rust_decimal::serde::float")]
    pub previous_unit_price: Decimal,
    #[serde(with = "rust_decimal::serde::float")]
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

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ProductDiscontinuedIntegrationEvent {
    pub id: Uuid,
    #[serde(with = "iso_utc")]
    pub occurred_on_utc: DateTime<Utc>,
    pub product_id: Uuid,
    pub sku: String,
}

impl IntegrationEvent for ProductDiscontinuedIntegrationEvent {
    const EVENT_TYPE_NAME: &'static str = "ProductDiscontinuedIntegrationEvent";

    fn event_id(&self) -> Uuid {
        self.id
    }

    fn occurred_on_utc(&self) -> DateTime<Utc> {
        self.occurred_on_utc
    }
}
