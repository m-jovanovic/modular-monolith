use chrono::{DateTime, Utc};
use orbit_common_domain::{iso_utc, iso_utc_opt};
use serde::{Deserialize, Serialize};
use uuid::Uuid;

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ShipmentItemResponse {
    pub id: Uuid,
    pub product_id: Uuid,
    pub sku: String,
    pub product_name: String,
    pub quantity: i32,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ShipmentResponse {
    pub id: Uuid,
    pub shipment_number: String,
    pub order_id: Uuid,
    pub order_number: String,
    pub recipient_name: String,
    pub shipping_street: String,
    pub shipping_city: String,
    pub shipping_country: String,
    pub shipping_postal_code: String,
    pub status: String,
    pub carrier: Option<String>,
    pub tracking_code: Option<String>,
    #[serde(with = "iso_utc")]
    pub created_at_utc: DateTime<Utc>,
    #[serde(with = "iso_utc_opt")]
    pub dispatched_at_utc: Option<DateTime<Utc>>,
    #[serde(with = "iso_utc_opt")]
    pub delivered_at_utc: Option<DateTime<Utc>>,
    pub items: Vec<ShipmentItemResponse>,
}
