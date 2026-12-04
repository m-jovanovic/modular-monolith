use chrono::{DateTime, Utc};
use orbit_common_domain::iso_utc;
use serde::{Deserialize, Serialize};
use uuid::Uuid;

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StockMovementResponse {
    pub id: Uuid,
    pub product_id: Uuid,
    pub sku: String,
    pub movement_type: String,
    pub quantity_delta: i32,
    pub reference: String,
    #[serde(with = "iso_utc")]
    pub occurred_at_utc: DateTime<Utc>,
}
