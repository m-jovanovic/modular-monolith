use chrono::{DateTime, Utc};
use uuid::Uuid;

#[derive(Debug, Clone)]
pub struct Category {
    pub id: Uuid,
    pub slug: String,
    pub name: String,
    pub description: String,
    pub created_at_utc: DateTime<Utc>,
}

impl Category {
    pub fn create(
        slug: &str,
        name: &str,
        description: &str,
        created_at_utc: DateTime<Utc>,
    ) -> Self {
        Self {
            id: Uuid::now_v7(),
            slug: slug.trim().to_ascii_lowercase(),
            name: name.trim().to_string(),
            description: description.trim().to_string(),
            created_at_utc,
        }
    }
}
