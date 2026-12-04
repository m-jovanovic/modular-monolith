use orbit_catalog_domain::CatalogErrors;
use orbit_common_application::{DateTimeProvider, Validator};
use orbit_common_domain::OrbitResult;
use rust_decimal::Decimal;
use uuid::Uuid;

use crate::abstractions::CatalogRepository;

pub struct UpdateProductPriceHandler;

impl UpdateProductPriceHandler {
    pub async fn handle(
        repo: &dyn CatalogRepository,
        clock: &dyn DateTimeProvider,
        product_id: Uuid,
        unit_price: Decimal,
    ) -> OrbitResult<()> {
        let mut v = Validator::new();
        v.not_nil_uuid(product_id, "ProductId");
        v.check(
            unit_price > Decimal::ZERO,
            "UnitPrice.GreaterThanZero",
            "'UnitPrice' must be greater than zero.",
        );
        v.finish()?;

        let Some(mut product) = repo.get_product_by_id(product_id).await? else {
            return Err(CatalogErrors::product_not_found(product_id));
        };
        product.update_price(unit_price, clock.utc_now())?;
        let events = product.take_domain_events();
        repo.update_product(&product, &events).await
    }
}
