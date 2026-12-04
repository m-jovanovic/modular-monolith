use std::sync::Arc;

use axum::extract::State;
use axum::http::StatusCode;
use axum::response::{IntoResponse, Response};
use axum::Json;
use orbit_catalog_application::CatalogModuleApi;
use orbit_common_presentation::api_problem;

pub(crate) async fn get_categories(State(api): State<Arc<CatalogModuleApi>>) -> Response {
    match api.get_categories().await {
        Ok(list) => (StatusCode::OK, Json(list)).into_response(),
        Err(err) => api_problem(err),
    }
}
