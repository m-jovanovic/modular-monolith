use orbit_catalog_domain::CatalogErrors;
use orbit_common_application::{DateTimeProvider, Validator};
use orbit_common_domain::OrbitResult;

use crate::abstractions::CatalogRepository;

use super::UpdateProductDetailsCommand;

pub struct UpdateProductDetailsHandler;

impl UpdateProductDetailsHandler {
    pub async fn handle(
        repo: &dyn CatalogRepository,
        clock: &dyn DateTimeProvider,
        cmd: UpdateProductDetailsCommand,
    ) -> OrbitResult<()> {
        let mut v = Validator::new();
        v.not_nil_uuid(cmd.product_id, "ProductId");
        v.not_empty(&cmd.name, "Name");
        v.max_len(&cmd.name, 200, "Name");
        v.max_len(&cmd.description, 2000, "Description");
        v.check(
            cmd.weight_grams > 0,
            "WeightGrams.GreaterThanZero",
            "'WeightGrams' must be greater than zero.",
        );
        v.finish()?;

        let Some(mut product) = repo.get_product_by_id(cmd.product_id).await? else {
            return Err(CatalogErrors::product_not_found(cmd.product_id));
        };
        product.update_details(&cmd.name, &cmd.description, cmd.weight_grams, clock.utc_now())?;
        let events = product.take_domain_events();
        repo.update_product(&product, &events).await
    }
}
