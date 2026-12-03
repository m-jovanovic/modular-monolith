use std::collections::HashMap;

use async_trait::async_trait;
use orbit_common_domain::OrbitResult;
use rust_decimal::Decimal;
use serde::{Deserialize, Serialize};
use uuid::Uuid;

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ProductSnapshot {
    pub product_id: Uuid,
    pub sku: String,
    pub name: String,
    #[serde(with = "rust_decimal::serde::float")]
    pub unit_price: Decimal,
    pub currency: String,
    pub weight_grams: i32,
}

#[async_trait]
pub trait CatalogPublicApi: Send + Sync {
    async fn get_active_products_by_ids(
        &self,
        product_ids: &[Uuid],
    ) -> OrbitResult<HashMap<Uuid, ProductSnapshot>>;
}
