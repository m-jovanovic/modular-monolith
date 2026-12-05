use chrono::{DateTime, Utc};
use orbit_common_domain::{AppError, OrbitResult};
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
    ) -> OrbitResult<Self> {
        if slug.trim().is_empty() || name.trim().is_empty() {
            return Err(AppError::problem(
                "Catalog.InvalidCategory",
                "Category slug and name are required.",
            ));
        }
        Ok(Self {
            id: Uuid::new_v4(),
            slug: slug.trim().to_ascii_lowercase(),
            name: name.trim().to_string(),
            description: description.trim().to_string(),
            created_at_utc,
        })
    }
}
