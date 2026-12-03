use std::sync::Arc;

use axum::extract::{Extension, Query, State};
use axum::http::{header, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::routing::{get, post, put};
use axum::{Json, Router};
use orbit_catalog_application::{
    CatalogModuleApi, CreateCategoryCommand, CreateProductCommand, SearchProductsQuery,
    UpdateProductDetailsCommand,
};
use orbit_common_presentation::{
    api_problem, parse_uuid_param, require_permission, ApiJson, AuthOutcome, RawIdPath,
};
use rust_decimal::Decimal;
use serde::Deserialize;
use uuid::Uuid;

const PERM_MODIFY_CATALOG: &str = "catalog:modify";

pub fn catalog_router(api: Arc<CatalogModuleApi>) -> Router {
    Router::new()
        .route(
            "/api/catalog/categories",
            get(get_categories).post(create_category),
        )
        .route(
            "/api/catalog/products",
            get(search_products).post(create_product),
        )
        .route(
            "/api/catalog/products/{id}",
            get(get_product_by_id).put(update_product_details),
        )
        .route("/api/catalog/products/{id}/publish", post(publish_product))
        .route(
            "/api/catalog/products/{id}/price",
            put(update_product_price),
        )
        .route(
            "/api/catalog/products/{id}/discontinue",
            post(discontinue_product),
        )
        .with_state(api)
}

async fn get_categories(State(api): State<Arc<CatalogModuleApi>>) -> Response {
    match api.get_categories().await {
        Ok(list) => (StatusCode::OK, Json(list)).into_response(),
        Err(err) => api_problem(err),
    }
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct CreateCategoryRequest {
    #[serde(default)]
    slug: String,
    #[serde(default)]
    name: String,
    description: Option<String>,
}

async fn create_category(
    State(api): State<Arc<CatalogModuleApi>>,
    auth: Option<Extension<AuthOutcome>>,
    ApiJson(req): ApiJson<CreateCategoryRequest>,
) -> Response {
    if let Err(resp) = require_permission(auth.as_ref().map(|e| &e.0), PERM_MODIFY_CATALOG) {
        return resp;
    }
    match api
        .create_category(CreateCategoryCommand {
            slug: req.slug,
            name: req.name,
            description: req.description.unwrap_or_default(),
        })
        .await
    {
        Ok(id) => (
            StatusCode::CREATED,
            [(header::LOCATION, format!("/api/catalog/categories/{id}"))],
            Json(serde_json::json!({ "categoryId": id })),
        )
            .into_response(),
        Err(err) => api_problem(err),
    }
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct SearchProductsParams {
    search: Option<String>,
    category_id: Option<String>,
    status: Option<String>,
    page: Option<i32>,
    page_size: Option<i32>,
}

async fn search_products(
    State(api): State<Arc<CatalogModuleApi>>,
    Query(params): Query<SearchProductsParams>,
) -> Response {
    let category_id = match params
        .category_id
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        Some(raw) => match Uuid::parse_str(raw) {
            Ok(id) => Some(id),
            Err(_) => {
                return api_problem(orbit_common_domain::AppError::single_validation(
                    "CategoryId.Invalid",
                    "Invalid categoryId UUID parameter.",
                ))
            }
        },
        None => None,
    };

    match api
        .search_products(SearchProductsQuery {
            search_term: params.search,
            category_id,
            status: params.status,
            page: params.page.unwrap_or(1),
            page_size: params.page_size.unwrap_or(25),
        })
        .await
    {
        Ok(paged) => (StatusCode::OK, Json(paged)).into_response(),
        Err(err) => api_problem(err),
    }
}

async fn get_product_by_id(
    State(api): State<Arc<CatalogModuleApi>>,
    axum::extract::Path(raw_id): RawIdPath,
) -> Response {
    let id = match parse_uuid_param(&raw_id, "id") {
        Ok(id) => id,
        Err(resp) => return resp,
    };
    match api.get_product_by_id(id).await {
        Ok(prod) => (StatusCode::OK, Json(prod)).into_response(),
        Err(err) => api_problem(err),
    }
}

fn default_reorder_threshold() -> i32 {
    5
}

fn default_publish_immediately() -> bool {
    true
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct CreateProductRequest {
    category_id: Uuid,
    #[serde(default)]
    sku: String,
    #[serde(default)]
    name: String,
    description: Option<String>,
    #[serde(with = "rust_decimal::serde::float")]
    unit_price: Decimal,
    currency: Option<String>,
    weight_grams: i32,
    #[serde(default)]
    initial_stock_quantity: i32,
    #[serde(default = "default_reorder_threshold")]
    reorder_threshold: i32,
    #[serde(default = "default_publish_immediately")]
    publish_immediately: bool,
}

async fn create_product(
    State(api): State<Arc<CatalogModuleApi>>,
    auth: Option<Extension<AuthOutcome>>,
    ApiJson(req): ApiJson<CreateProductRequest>,
) -> Response {
    if let Err(resp) = require_permission(auth.as_ref().map(|e| &e.0), PERM_MODIFY_CATALOG) {
        return resp;
    }
    match api
        .create_product(CreateProductCommand {
            category_id: req.category_id,
            sku: req.sku,
            name: req.name,
            description: req.description.unwrap_or_default(),
            unit_price: req.unit_price,
            currency: req.currency.unwrap_or_else(|| "USD".to_string()),
            weight_grams: req.weight_grams,
            initial_stock_quantity: req.initial_stock_quantity,
            reorder_threshold: req.reorder_threshold,
            publish_immediately: req.publish_immediately,
        })
        .await
    {
        Ok(id) => (
            StatusCode::CREATED,
            [(header::LOCATION, format!("/api/catalog/products/{id}"))],
            Json(serde_json::json!({ "productId": id })),
        )
            .into_response(),
        Err(err) => api_problem(err),
    }
}

async fn publish_product(
    State(api): State<Arc<CatalogModuleApi>>,
    auth: Option<Extension<AuthOutcome>>,
    axum::extract::Path(raw_id): RawIdPath,
) -> Response {
    if let Err(resp) = require_permission(auth.as_ref().map(|e| &e.0), PERM_MODIFY_CATALOG) {
        return resp;
    }
    let id = match parse_uuid_param(&raw_id, "id") {
        Ok(id) => id,
        Err(resp) => return resp,
    };
    match api.publish_product(id).await {
        Ok(()) => StatusCode::NO_CONTENT.into_response(),
        Err(err) => api_problem(err),
    }
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct UpdateProductDetailsRequest {
    #[serde(default)]
    name: String,
    description: Option<String>,
    weight_grams: i32,
}

async fn update_product_details(
    State(api): State<Arc<CatalogModuleApi>>,
    auth: Option<Extension<AuthOutcome>>,
    axum::extract::Path(raw_id): RawIdPath,
    ApiJson(req): ApiJson<UpdateProductDetailsRequest>,
) -> Response {
    if let Err(resp) = require_permission(auth.as_ref().map(|e| &e.0), PERM_MODIFY_CATALOG) {
        return resp;
    }
    let id = match parse_uuid_param(&raw_id, "id") {
        Ok(id) => id,
        Err(resp) => return resp,
    };
    match api
        .update_product_details(UpdateProductDetailsCommand {
            product_id: id,
            name: req.name,
            description: req.description.unwrap_or_default(),
            weight_grams: req.weight_grams,
        })
        .await
    {
        Ok(()) => StatusCode::NO_CONTENT.into_response(),
        Err(err) => api_problem(err),
    }
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct UpdateProductPriceRequest {
    #[serde(with = "rust_decimal::serde::float")]
    unit_price: Decimal,
}

async fn update_product_price(
    State(api): State<Arc<CatalogModuleApi>>,
    auth: Option<Extension<AuthOutcome>>,
    axum::extract::Path(raw_id): RawIdPath,
    ApiJson(req): ApiJson<UpdateProductPriceRequest>,
) -> Response {
    if let Err(resp) = require_permission(auth.as_ref().map(|e| &e.0), PERM_MODIFY_CATALOG) {
        return resp;
    }
    let id = match parse_uuid_param(&raw_id, "id") {
        Ok(id) => id,
        Err(resp) => return resp,
    };
    match api.update_product_price(id, req.unit_price).await {
        Ok(()) => StatusCode::NO_CONTENT.into_response(),
        Err(err) => api_problem(err),
    }
}

async fn discontinue_product(
    State(api): State<Arc<CatalogModuleApi>>,
    auth: Option<Extension<AuthOutcome>>,
    axum::extract::Path(raw_id): RawIdPath,
) -> Response {
    if let Err(resp) = require_permission(auth.as_ref().map(|e| &e.0), PERM_MODIFY_CATALOG) {
        return resp;
    }
    let id = match parse_uuid_param(&raw_id, "id") {
        Ok(id) => id,
        Err(resp) => return resp,
    };
    match api.discontinue_product(id).await {
        Ok(()) => StatusCode::NO_CONTENT.into_response(),
        Err(err) => api_problem(err),
    }
}
