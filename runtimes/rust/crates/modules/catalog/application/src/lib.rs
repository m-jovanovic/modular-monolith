pub mod abstractions;
pub mod categories;
pub mod module_api;
pub mod products;

pub use abstractions::{CatalogReadRepository, CatalogRepository};
pub use categories::create_category::{CreateCategoryCommand, CreateCategoryHandler};
pub use categories::get_categories::{CategoryResponse, GetCategoriesHandler};
pub use module_api::CatalogModuleApi;
pub use products::create_product::{CreateProductCommand, CreateProductHandler};
pub use products::discontinue_product::{
    DiscontinueProductHandler, ProductDiscontinuedDomainEventHandler,
};
pub use products::get_product_by_id::{GetProductByIdHandler, ProductResponse};
pub use products::publish_product::{ProductPublishedDomainEventHandler, PublishProductHandler};
pub use products::search_products::{SearchProductsHandler, SearchProductsQuery};
pub use products::update_product_details::{
    UpdateProductDetailsCommand, UpdateProductDetailsHandler,
};
pub use products::update_product_price::{
    ProductPriceUpdatedDomainEventHandler, UpdateProductPriceHandler,
};
