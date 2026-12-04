use orbit_catalog_domain::CatalogErrors;
use orbit_common_domain::OrbitResult;
use uuid::Uuid;

use crate::abstractions::CatalogReadRepository;

use super::ProductResponse;

pub struct GetProductByIdHandler;

impl GetProductByIdHandler {
    pub async fn handle(
        read_repo: &dyn CatalogReadRepository,
        product_id: Uuid,
    ) -> OrbitResult<ProductResponse> {
        read_repo
            .get_product_by_id(product_id)
            .await?
            .ok_or_else(|| CatalogErrors::product_not_found(product_id))
    }
}
