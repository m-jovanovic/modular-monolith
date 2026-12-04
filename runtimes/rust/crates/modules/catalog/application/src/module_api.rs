use std::sync::Arc;

use chrono::{DateTime, Utc};
use orbit_catalog_domain::{
    ProductDiscontinuedDomainEvent, ProductPriceUpdatedDomainEvent, ProductPublishedDomainEvent,
};
use orbit_common_application::{DateTimeProvider, EventBus, PagedList};
use orbit_common_domain::OrbitResult;
use rust_decimal::Decimal;
use uuid::Uuid;

use crate::abstractions::{CatalogReadRepository, CatalogRepository};
use crate::categories::create_category::{CreateCategoryCommand, CreateCategoryHandler};
use crate::categories::get_categories::{CategoryResponse, GetCategoriesHandler};
use crate::products::create_product::{CreateProductCommand, CreateProductHandler};
use crate::products::discontinue_product::{
    DiscontinueProductHandler, ProductDiscontinuedDomainEventHandler,
};
use crate::products::get_product_by_id::{GetProductByIdHandler, ProductResponse};
use crate::products::publish_product::{
    ProductPublishedDomainEventHandler, PublishProductHandler,
};
use crate::products::search_products::{SearchProductsHandler, SearchProductsQuery};
use crate::products::update_product_details::{
    UpdateProductDetailsCommand, UpdateProductDetailsHandler,
};
use crate::products::update_product_price::{
    ProductPriceUpdatedDomainEventHandler, UpdateProductPriceHandler,
};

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
        CreateCategoryHandler::handle(self.repo.as_ref(), self.clock.as_ref(), cmd).await
    }

    pub async fn get_categories(&self) -> OrbitResult<Vec<CategoryResponse>> {
        GetCategoriesHandler::handle(self.read_repo.as_ref()).await
    }

    pub async fn create_product(&self, cmd: CreateProductCommand) -> OrbitResult<Uuid> {
        CreateProductHandler::handle(self.repo.as_ref(), self.clock.as_ref(), cmd).await
    }

    pub async fn publish_product(&self, product_id: Uuid) -> OrbitResult<()> {
        PublishProductHandler::handle(self.repo.as_ref(), self.clock.as_ref(), product_id).await
    }

    pub async fn update_product_details(&self, cmd: UpdateProductDetailsCommand) -> OrbitResult<()> {
        UpdateProductDetailsHandler::handle(self.repo.as_ref(), self.clock.as_ref(), cmd).await
    }

    pub async fn update_product_price(
        &self,
        product_id: Uuid,
        unit_price: Decimal,
    ) -> OrbitResult<()> {
        UpdateProductPriceHandler::handle(
            self.repo.as_ref(),
            self.clock.as_ref(),
            product_id,
            unit_price,
        )
        .await
    }

    pub async fn discontinue_product(&self, product_id: Uuid) -> OrbitResult<()> {
        DiscontinueProductHandler::handle(self.repo.as_ref(), self.clock.as_ref(), product_id).await
    }

    pub async fn get_product_by_id(&self, product_id: Uuid) -> OrbitResult<ProductResponse> {
        GetProductByIdHandler::handle(self.read_repo.as_ref(), product_id).await
    }

    pub async fn search_products(
        &self,
        query: SearchProductsQuery,
    ) -> OrbitResult<PagedList<ProductResponse>> {
        SearchProductsHandler::handle(self.read_repo.as_ref(), query).await
    }

    pub async fn on_product_published_domain_event(
        &self,
        event_id: Uuid,
        occurred_on_utc: DateTime<Utc>,
        ev: ProductPublishedDomainEvent,
    ) -> OrbitResult<()> {
        ProductPublishedDomainEventHandler::handle(
            self.event_bus.as_ref(),
            event_id,
            occurred_on_utc,
            ev,
        )
        .await
    }

    pub async fn on_product_price_updated_domain_event(
        &self,
        event_id: Uuid,
        occurred_on_utc: DateTime<Utc>,
        ev: ProductPriceUpdatedDomainEvent,
    ) -> OrbitResult<()> {
        ProductPriceUpdatedDomainEventHandler::handle(
            self.event_bus.as_ref(),
            event_id,
            occurred_on_utc,
            ev,
        )
        .await
    }

    pub async fn on_product_discontinued_domain_event(
        &self,
        event_id: Uuid,
        occurred_on_utc: DateTime<Utc>,
        ev: ProductDiscontinuedDomainEvent,
    ) -> OrbitResult<()> {
        ProductDiscontinuedDomainEventHandler::handle(
            self.event_bus.as_ref(),
            event_id,
            occurred_on_utc,
            ev,
        )
        .await
    }
}
