use chrono::{DateTime, Utc};
use orbit_common_application::IntegrationEvent;
use orbit_common_domain::iso_utc;
use rust_decimal::Decimal;
use serde::{Deserialize, Serialize};
use uuid::Uuid;

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct OrderLineItemContract {
    pub product_id: Uuid,
    pub sku: String,
    pub product_name: String,
    pub quantity: i32,
    #[serde(with = "rust_decimal::serde::float")]
    pub unit_price: Decimal,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct OrderPlacedIntegrationEvent {
    pub id: Uuid,
    #[serde(with = "iso_utc")]
    pub occurred_on_utc: DateTime<Utc>,
    pub order_id: Uuid,
    pub order_number: String,
    pub customer_id: Uuid,
    pub customer_name: String,
    pub customer_email: String,
    pub shipping_street: String,
    pub shipping_city: String,
    pub shipping_country: String,
    pub shipping_postal_code: String,
    pub items: Vec<OrderLineItemContract>,
}

impl IntegrationEvent for OrderPlacedIntegrationEvent {
    const EVENT_TYPE_NAME: &'static str = "OrderPlacedIntegrationEvent";

    fn event_id(&self) -> Uuid {
        self.id
    }

    fn occurred_on_utc(&self) -> DateTime<Utc> {
        self.occurred_on_utc
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct OrderCancelledIntegrationEvent {
    pub id: Uuid,
    #[serde(with = "iso_utc")]
    pub occurred_on_utc: DateTime<Utc>,
    pub order_id: Uuid,
    pub order_number: String,
    pub reason: String,
}

impl IntegrationEvent for OrderCancelledIntegrationEvent {
    const EVENT_TYPE_NAME: &'static str = "OrderCancelledIntegrationEvent";

    fn event_id(&self) -> Uuid {
        self.id
    }

    fn occurred_on_utc(&self) -> DateTime<Utc> {
        self.occurred_on_utc
    }
}
