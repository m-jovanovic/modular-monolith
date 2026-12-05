use std::collections::HashMap;

use async_trait::async_trait;
use orbit_common_domain::OrbitResult;
use uuid::Uuid;

use crate::catalog::contracts::public_api::ProductSnapshot;

#[async_trait]
pub trait CatalogPublicApi: Send + Sync {
    async fn get_active_products_by_ids(
        &self,
        product_ids: &[Uuid],
    ) -> OrbitResult<HashMap<Uuid, ProductSnapshot>>;
}
