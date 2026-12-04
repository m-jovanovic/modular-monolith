use std::sync::Arc;

use axum::extract::{Extension, State};
use axum::http::{header, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::Json;
use orbit_catalog_application::{CatalogModuleApi, CreateProductCommand};
use orbit_common_presentation::{api_problem, require_permission, ApiJson, AuthOutcome};
use rust_decimal::Decimal;
use serde::Deserialize;
use uuid::Uuid;

use crate::permissions::PERM_MODIFY_CATALOG;

fn default_reorder_threshold() -> i32 {
    5
}

fn default_publish_immediately() -> bool {
    true
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct CreateProductRequest {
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

pub(crate) async fn create_product(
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
