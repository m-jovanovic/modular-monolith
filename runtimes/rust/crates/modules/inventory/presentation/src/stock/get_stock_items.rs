use std::sync::Arc;

use axum::extract::{Query, State};
use axum::http::StatusCode;
use axum::response::{IntoResponse, Response};
use axum::Json;
use orbit_common_presentation::api_problem;
use orbit_inventory_application::InventoryModuleApi;
use serde::Deserialize;

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct StockQueryParams {
    low_stock_only: Option<bool>,
}

pub(crate) async fn get_stock_items(
    State(api): State<Arc<InventoryModuleApi>>,
    Query(params): Query<StockQueryParams>,
) -> Response {
    match api
        .get_stock_items(params.low_stock_only.unwrap_or(false))
        .await
    {
        Ok(items) => (StatusCode::OK, Json(items)).into_response(),
        Err(err) => api_problem(err),
    }
}
