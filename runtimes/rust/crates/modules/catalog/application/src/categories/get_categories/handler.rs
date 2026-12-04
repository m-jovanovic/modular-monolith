use orbit_common_domain::OrbitResult;

use crate::abstractions::CatalogReadRepository;

use super::CategoryResponse;

pub struct GetCategoriesHandler;

impl GetCategoriesHandler {
    pub async fn handle(read_repo: &dyn CatalogReadRepository) -> OrbitResult<Vec<CategoryResponse>> {
        read_repo.get_categories().await
    }
}
