use std::sync::Arc;

use async_trait::async_trait;
use chrono::{DateTime, Utc};
use orbit_catalog_domain::{
    CatalogErrors, Category, Product, ProductDiscontinuedDomainEvent,
    ProductPriceUpdatedDomainEvent, ProductPublishedDomainEvent,
};
use orbit_catalog_integration_events::{
    ProductDiscontinuedIntegrationEvent, ProductPriceUpdatedIntegrationEvent,
    ProductPublishedIntegrationEvent,
};
use orbit_common_application::{
    publish_integration_event, DateTimeProvider, EventBus, PagedList, Validator,
};
use orbit_common_domain::{iso_utc, DomainEventEnvelope, OrbitResult};
use rust_decimal::Decimal;
use serde::{Deserialize, Serialize};
use uuid::Uuid;

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CategoryResponse {
    pub id: Uuid,
    pub slug: String,
    pub name: String,
    pub description: String,
    pub product_count: i32,
    #[serde(with = "iso_utc")]
    pub created_at_utc: DateTime<Utc>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ProductResponse {
    pub id: Uuid,
    pub category_id: Uuid,
    pub category_name: String,
    pub sku: String,
    pub name: String,
    pub description: String,
    #[serde(with = "rust_decimal::serde::float")]
    pub unit_price: Decimal,
    pub currency: String,
    pub weight_grams: i32,
    pub initial_stock_quantity: i32,
    pub reorder_threshold: i32,
    pub status: String,
    #[serde(with = "iso_utc")]
    pub created_at_utc: DateTime<Utc>,
    #[serde(with = "iso_utc")]
    pub updated_at_utc: DateTime<Utc>,
}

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

#[derive(Debug, Clone)]
pub struct CreateCategoryCommand {
    pub slug: String,
    pub name: String,
    pub description: String,
}

#[derive(Debug, Clone)]
pub struct CreateProductCommand {
    pub category_id: Uuid,
    pub sku: String,
    pub name: String,
    pub description: String,
    pub unit_price: Decimal,
    pub currency: String,
    pub weight_grams: i32,
    pub initial_stock_quantity: i32,
    pub reorder_threshold: i32,
    pub publish_immediately: bool,
}

#[derive(Debug, Clone)]
pub struct UpdateProductDetailsCommand {
    pub product_id: Uuid,
    pub name: String,
    pub description: String,
    pub weight_grams: i32,
}

#[derive(Debug, Clone)]
pub struct SearchProductsQuery {
    pub search_term: Option<String>,
    pub category_id: Option<Uuid>,
    pub status: Option<String>,
    pub page: i32,
    pub page_size: i32,
}

fn is_slug_or_sku_chars(raw: &str) -> bool {
    !raw.is_empty() && raw.chars().all(|c| c.is_ascii_alphanumeric() || c == '-')
}

pub struct CatalogModuleApi {
    repo: Arc<dyn CatalogRepository>,
    read_repo: Arc<dyn CatalogReadRepository>,
    clock: Arc<dyn DateTimeProvider>,
    event_bus: Arc<dyn EventBus>,
}

impl CatalogModuleApi {
    pub fn new(
        repo: Arc<dyn CatalogRepository>,
        read_repo: Arc<dyn CatalogReadRepository>,
        clock: Arc<dyn DateTimeProvider>,
        event_bus: Arc<dyn EventBus>,
    ) -> Self {
        Self {
            repo,
            read_repo,
            clock,
            event_bus,
        }
    }

    pub async fn create_category(&self, cmd: CreateCategoryCommand) -> OrbitResult<Uuid> {
        let mut v = Validator::new();
        v.not_empty(&cmd.slug, "Slug");
        v.max_len(&cmd.slug, 80, "Slug");
        v.check(
            is_slug_or_sku_chars(cmd.slug.trim()),
            "Slug.InvalidFormat",
            "'Slug' must match ^[a-zA-Z0-9-]+$.",
        );
        v.not_empty(&cmd.name, "Name");
        v.max_len(&cmd.name, 120, "Name");
        v.max_len(&cmd.description, 500, "Description");
        v.finish()?;

        let slug = cmd.slug.trim().to_ascii_lowercase();
        if self.repo.exists_category_by_slug(&slug).await? {
            return Err(CatalogErrors::category_slug_exists());
        }

        let category = Category::create(&slug, &cmd.name, &cmd.description, self.clock.utc_now())?;
        self.repo.insert_category(&category).await?;
        Ok(category.id)
    }

    pub async fn get_categories(&self) -> OrbitResult<Vec<CategoryResponse>> {
        self.read_repo.get_categories().await
    }

    pub async fn create_product(&self, cmd: CreateProductCommand) -> OrbitResult<Uuid> {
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

        if self.repo.get_category_by_id(cmd.category_id).await?.is_none() {
            return Err(CatalogErrors::category_not_found(cmd.category_id));
        }

        let normalized_sku = cmd.sku.trim().to_ascii_uppercase();
        if self.repo.exists_product_by_sku(&normalized_sku).await? {
            return Err(CatalogErrors::duplicate_sku(&normalized_sku));
        }

        let now = self.clock.utc_now();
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
        self.repo.insert_product(&product, &events).await?;
        Ok(product.id)
    }

    pub async fn publish_product(&self, product_id: Uuid) -> OrbitResult<()> {
        let mut v = Validator::new();
        v.not_nil_uuid(product_id, "ProductId");
        v.finish()?;

        let Some(mut product) = self.repo.get_product_by_id(product_id).await? else {
            return Err(CatalogErrors::product_not_found(product_id));
        };
        product.publish(self.clock.utc_now())?;
        let events = product.take_domain_events();
        self.repo.update_product(&product, &events).await
    }

    pub async fn update_product_details(&self, cmd: UpdateProductDetailsCommand) -> OrbitResult<()> {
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

        let Some(mut product) = self.repo.get_product_by_id(cmd.product_id).await? else {
            return Err(CatalogErrors::product_not_found(cmd.product_id));
        };
        product.update_details(
            &cmd.name,
            &cmd.description,
            cmd.weight_grams,
            self.clock.utc_now(),
        )?;
        let events = product.take_domain_events();
        self.repo.update_product(&product, &events).await
    }

    pub async fn update_product_price(
        &self,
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

        let Some(mut product) = self.repo.get_product_by_id(product_id).await? else {
            return Err(CatalogErrors::product_not_found(product_id));
        };
        product.update_price(unit_price, self.clock.utc_now())?;
        let events = product.take_domain_events();
        self.repo.update_product(&product, &events).await
    }

    pub async fn discontinue_product(&self, product_id: Uuid) -> OrbitResult<()> {
        let mut v = Validator::new();
        v.not_nil_uuid(product_id, "ProductId");
        v.finish()?;

        let Some(mut product) = self.repo.get_product_by_id(product_id).await? else {
            return Err(CatalogErrors::product_not_found(product_id));
        };
        product.discontinue(self.clock.utc_now())?;
        let events = product.take_domain_events();
        self.repo.update_product(&product, &events).await
    }

    pub async fn get_product_by_id(&self, product_id: Uuid) -> OrbitResult<ProductResponse> {
        self.read_repo
            .get_product_by_id(product_id)
            .await?
            .ok_or_else(|| CatalogErrors::product_not_found(product_id))
    }

    pub async fn search_products(
        &self,
        query: SearchProductsQuery,
    ) -> OrbitResult<PagedList<ProductResponse>> {
        let page = query.page.max(1);
        let page_size = query.page_size.clamp(1, 100);
        let search = query
            .search_term
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty());
        let status = query
            .status
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty());

        self.read_repo
            .search_products(search, query.category_id, status, page, page_size)
            .await
    }

    pub async fn on_product_published_domain_event(
        &self,
        event_id: Uuid,
        occurred_on_utc: DateTime<Utc>,
        ev: ProductPublishedDomainEvent,
    ) -> OrbitResult<()> {
        publish_integration_event(
            self.event_bus.as_ref(),
            &ProductPublishedIntegrationEvent {
                id: event_id,
                occurred_on_utc,
                product_id: ev.product_id,
                sku: ev.sku,
                name: ev.name,
                unit_price: ev.unit_price,
                currency: ev.currency,
                initial_stock_quantity: ev.initial_stock_quantity,
                reorder_threshold: ev.reorder_threshold,
            },
        )
        .await
    }

    pub async fn on_product_price_updated_domain_event(
        &self,
        event_id: Uuid,
        occurred_on_utc: DateTime<Utc>,
        ev: ProductPriceUpdatedDomainEvent,
    ) -> OrbitResult<()> {
        publish_integration_event(
            self.event_bus.as_ref(),
            &ProductPriceUpdatedIntegrationEvent {
                id: event_id,
                occurred_on_utc,
                product_id: ev.product_id,
                sku: ev.sku,
                previous_unit_price: ev.previous_unit_price,
                new_unit_price: ev.new_unit_price,
                currency: ev.currency,
            },
        )
        .await
    }

    pub async fn on_product_discontinued_domain_event(
        &self,
        event_id: Uuid,
        occurred_on_utc: DateTime<Utc>,
        ev: ProductDiscontinuedDomainEvent,
    ) -> OrbitResult<()> {
        publish_integration_event(
            self.event_bus.as_ref(),
            &ProductDiscontinuedIntegrationEvent {
                id: event_id,
                occurred_on_utc,
                product_id: ev.product_id,
                sku: ev.sku,
            },
        )
        .await
    }
}
