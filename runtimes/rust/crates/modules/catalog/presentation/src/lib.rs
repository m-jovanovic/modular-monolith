mod categories;
mod permissions;
mod products;

use std::sync::Arc;

use axum::routing::{get, post, put};
use axum::Router;
use orbit_catalog_application::CatalogModuleApi;

pub fn catalog_router(api: Arc<CatalogModuleApi>) -> Router {
    Router::new()
        .route(
            "/api/catalog/categories",
            get(categories::get_categories).post(categories::create_category),
        )
        .route(
            "/api/catalog/products",
            get(products::search_products).post(products::create_product),
        )
        .route(
            "/api/catalog/products/{id}",
            get(products::get_product_by_id).put(products::update_product_details),
        )
        .route(
            "/api/catalog/products/{id}/publish",
            post(products::publish_product),
        )
        .route(
            "/api/catalog/products/{id}/price",
            put(products::update_product_price),
        )
        .route(
            "/api/catalog/products/{id}/discontinue",
            post(products::discontinue_product),
        )
        .with_state(api)
}
