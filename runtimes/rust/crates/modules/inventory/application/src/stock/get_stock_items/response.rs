use chrono::{DateTime, Utc};
use orbit_common_domain::iso_utc;
use serde::{Deserialize, Serialize};
use uuid::Uuid;

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StockItemResponse {
    pub id: Uuid,
    pub product_id: Uuid,
    pub sku: String,
    pub product_name: String,
    pub quantity_on_hand: i32,
    pub quantity_reserved: i32,
    pub available_quantity: i32,
    pub reorder_threshold: i32,
    pub is_low_stock: bool,
    pub is_discontinued: bool,
    #[serde(with = "iso_utc")]
    pub updated_at_utc: DateTime<Utc>,
}
