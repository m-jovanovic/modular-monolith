use std::collections::HashMap;

use async_trait::async_trait;
use orbit_catalog_public_api::{CatalogPublicApi, ProductSnapshot};
use orbit_common_domain::{AppError, OrbitResult};
use sqlx::{PgPool, Row};
use uuid::Uuid;

pub(crate) struct PgCatalogPublicApi {
    pub(crate) pool: PgPool,
}

#[async_trait]
impl CatalogPublicApi for PgCatalogPublicApi {
    async fn get_active_products_by_ids(
        &self,
        product_ids: &[Uuid],
    ) -> OrbitResult<HashMap<Uuid, ProductSnapshot>> {
        if product_ids.is_empty() {
            return Ok(HashMap::new());
        }

        let rows = sqlx::query(
            r#"SELECT id, sku, name, unit_price, currency, weight_grams
               FROM catalog.products
               WHERE id = ANY($1) AND status = 'Active'"#,
        )
        .bind(product_ids)
        .fetch_all(&self.pool)
        .await
        .map_err(|e| AppError::failure("Catalog.PublicApiError", e.to_string()))?;

        let mut map = HashMap::with_capacity(rows.len());
        for r in rows {
            let id: Uuid = r.get("id");
            map.insert(
                id,
                ProductSnapshot {
                    product_id: id,
                    sku: r.get("sku"),
                    name: r.get("name"),
                    unit_price: r.get("unit_price"),
                    currency: r.get("currency"),
                    weight_grams: r.get("weight_grams"),
                },
            );
        }
        Ok(map)
    }
}
