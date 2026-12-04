use async_trait::async_trait;
use orbit_catalog_domain::{Category, Product};
use orbit_common_domain::{DomainEventEnvelope, OrbitResult};
use uuid::Uuid;

#[async_trait]
pub trait CatalogRepository: Send + Sync {
    async fn get_category_by_id(&self, id: Uuid) -> OrbitResult<Option<Category>>;
    async fn exists_category_by_slug(&self, slug: &str) -> OrbitResult<bool>;
    async fn insert_category(&self, category: &Category) -> OrbitResult<()>;

    async fn get_product_by_id(&self, id: Uuid) -> OrbitResult<Option<Product>>;
    async fn exists_product_by_sku(&self, sku: &str) -> OrbitResult<bool>;
    async fn insert_product(
        &self,
        product: &Product,
        events: &[DomainEventEnvelope],
    ) -> OrbitResult<()>;
    async fn update_product(
        &self,
        product: &Product,
        events: &[DomainEventEnvelope],
    ) -> OrbitResult<()>;
}
