use chrono::{DateTime, Utc};
use orbit_common_domain::iso_utc;
use serde::{Deserialize, Serialize};
use uuid::Uuid;

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CategoryResponse {
    pub id: Uuid,
    pub slug: String,
    pub name: String,
    pub description: String,
    pub product_count: i32,
    #[serde(with = "iso_utc")]
    pub created_at_utc: DateTime<Utc>,
}
