use async_trait::async_trait;
use orbit_common_application::PagedList;
use orbit_common_domain::OrbitResult;
use uuid::Uuid;

use crate::categories::get_categories::CategoryResponse;
use crate::products::get_product_by_id::ProductResponse;

#[async_trait]
pub trait CatalogReadRepository: Send + Sync {
    async fn get_categories(&self) -> OrbitResult<Vec<CategoryResponse>>;
    async fn get_product_by_id(&self, product_id: Uuid) -> OrbitResult<Option<ProductResponse>>;
    async fn search_products(
        &self,
        search_term: Option<&str>,
        category_id: Option<Uuid>,
        status: Option<&str>,
        page: i32,
        page_size: i32,
    ) -> OrbitResult<PagedList<ProductResponse>>;
}
