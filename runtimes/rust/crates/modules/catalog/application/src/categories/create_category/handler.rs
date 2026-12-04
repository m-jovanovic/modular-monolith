use orbit_catalog_domain::{CatalogErrors, Category};
use orbit_common_application::{DateTimeProvider, Validator};
use orbit_common_domain::OrbitResult;
use uuid::Uuid;

use crate::abstractions::validation::is_slug_or_sku_chars;
use crate::abstractions::CatalogRepository;

use super::CreateCategoryCommand;

pub struct CreateCategoryHandler;

impl CreateCategoryHandler {
    pub async fn handle(
        repo: &dyn CatalogRepository,
        clock: &dyn DateTimeProvider,
        cmd: CreateCategoryCommand,
    ) -> OrbitResult<Uuid> {
        let mut v = Validator::new();
        v.not_empty(&cmd.slug, "Slug");
        v.max_len(&cmd.slug, 80, "Slug");
        v.check(
            is_slug_or_sku_chars(cmd.slug.trim()),
            "Slug.InvalidFormat",
            "'Slug' must match ^[a-zA-Z0-9-]+$.",
        );
        v.not_empty(&cmd.name, "Name");
        v.max_len(&cmd.name, 120, "Name");
        v.max_len(&cmd.description, 500, "Description");
        v.finish()?;

        let slug = cmd.slug.trim().to_ascii_lowercase();
        if repo.exists_category_by_slug(&slug).await? {
            return Err(CatalogErrors::category_slug_exists());
        }

        let category = Category::create(&slug, &cmd.name, &cmd.description, clock.utc_now())?;
        repo.insert_category(&category).await?;
        Ok(category.id)
    }
}
