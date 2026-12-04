use std::sync::Arc;

use axum::extract::State;
use axum::http::StatusCode;
use axum::response::{IntoResponse, Response};
use axum::Json;
use orbit_catalog_application::CatalogModuleApi;
use orbit_common_presentation::{api_problem, parse_uuid_param, RawIdPath};

pub(crate) async fn get_product_by_id(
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
