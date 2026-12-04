use orbit_catalog_domain::{CatalogErrors, Product};
use orbit_common_application::{DateTimeProvider, Validator};
use orbit_common_domain::OrbitResult;
use rust_decimal::Decimal;
use uuid::Uuid;

use crate::abstractions::validation::is_slug_or_sku_chars;
use crate::abstractions::CatalogRepository;

use super::CreateProductCommand;

pub struct CreateProductHandler;

impl CreateProductHandler {
    pub async fn handle(
        repo: &dyn CatalogRepository,
        clock: &dyn DateTimeProvider,
        cmd: CreateProductCommand,
    ) -> OrbitResult<Uuid> {
        let mut v = Validator::new();
        v.not_nil_uuid(cmd.category_id, "CategoryId");
        v.not_empty(&cmd.sku, "Sku");
        v.max_len(&cmd.sku, 40, "Sku");
        v.check(
            is_slug_or_sku_chars(cmd.sku.trim()),
            "Sku.InvalidFormat",
            "'Sku' must match ^[a-zA-Z0-9-]+$.",
        );
        v.not_empty(&cmd.name, "Name");
        v.max_len(&cmd.name, 200, "Name");
        v.max_len(&cmd.description, 2000, "Description");
        v.check(
            cmd.unit_price > Decimal::ZERO,
            "UnitPrice.GreaterThanZero",
            "'UnitPrice' must be greater than zero.",
        );
        v.check(
            cmd.currency.trim().len() == 3,
            "Currency.Length",
            "'Currency' must be a 3-letter ISO currency code.",
        );
        v.check(
            cmd.weight_grams > 0,
            "WeightGrams.GreaterThanZero",
            "'WeightGrams' must be greater than zero.",
        );
        v.check(
            cmd.initial_stock_quantity >= 0,
            "InitialStockQuantity.NonNegative",
            "'InitialStockQuantity' must be non-negative.",
        );
        v.check(
            cmd.reorder_threshold >= 0,
            "ReorderThreshold.NonNegative",
            "'ReorderThreshold' must be non-negative.",
        );
        v.finish()?;

        if repo.get_category_by_id(cmd.category_id).await?.is_none() {
            return Err(CatalogErrors::category_not_found(cmd.category_id));
        }

        let normalized_sku = cmd.sku.trim().to_ascii_uppercase();
        if repo.exists_product_by_sku(&normalized_sku).await? {
            return Err(CatalogErrors::duplicate_sku(&normalized_sku));
        }

        let now = clock.utc_now();
        let mut product = Product::create_draft(
            cmd.category_id,
            &normalized_sku,
            &cmd.name,
            &cmd.description,
            cmd.unit_price,
            &cmd.currency,
            cmd.weight_grams,
            cmd.initial_stock_quantity,
            cmd.reorder_threshold,
            now,
        )?;

        if cmd.publish_immediately {
            product.publish(now)?;
        }

        let events = product.take_domain_events();
        repo.insert_product(&product, &events).await?;
        Ok(product.id)
    }
}
