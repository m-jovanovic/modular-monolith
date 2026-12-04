use chrono::{DateTime, Utc};
use orbit_common_domain::iso_utc;
use serde::{Deserialize, Serialize};
use uuid::Uuid;

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct UserResponse {
    pub id: Uuid,
    pub email: String,
    pub first_name: String,
    pub last_name: String,
    pub is_active: bool,
    #[serde(with = "iso_utc")]
    pub created_at_utc: DateTime<Utc>,
    pub roles: Vec<String>,
}
