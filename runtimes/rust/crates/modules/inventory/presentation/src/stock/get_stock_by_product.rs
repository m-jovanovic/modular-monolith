use std::sync::Arc;

use axum::extract::State;
use axum::http::StatusCode;
use axum::response::{IntoResponse, Response};
use axum::Json;
use orbit_common_presentation::{api_problem, parse_uuid_param, RawIdPath};
use orbit_inventory_application::InventoryModuleApi;

pub(crate) async fn get_stock_by_product(
    State(api): State<Arc<InventoryModuleApi>>,
    axum::extract::Path(raw_product_id): RawIdPath,
) -> Response {
    let product_id = match parse_uuid_param(&raw_product_id, "productId") {
        Ok(id) => id,
        Err(resp) => return resp,
    };
    match api.get_stock_by_product(product_id).await {
        Ok(item) => (StatusCode::OK, Json(item)).into_response(),
        Err(err) => api_problem(err),
    }
}
