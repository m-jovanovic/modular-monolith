use chrono::{DateTime, Utc};
use orbit_common_domain::iso_utc;
use serde::Serialize;
use uuid::Uuid;

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct PurchaseOrderResponse {
    pub id: Uuid,
    pub product_id: Uuid,
    pub sku: String,
    pub product_name: String,
    pub supplier: String,
    pub ordered_quantity: i32,
    pub received_quantity: i32,
    pub status: String,
    #[serde(with = "iso_utc")]
    pub created_at_utc: DateTime<Utc>,
    #[serde(with = "iso_utc")]
    pub updated_at_utc: DateTime<Utc>,
}
