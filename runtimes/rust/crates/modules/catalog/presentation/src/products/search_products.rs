use std::sync::Arc;

use axum::extract::{Query, State};
use axum::http::StatusCode;
use axum::response::{IntoResponse, Response};
use axum::Json;
use orbit_catalog_application::{CatalogModuleApi, SearchProductsQuery};
use orbit_common_domain::AppError;
use orbit_common_presentation::api_problem;
use serde::Deserialize;
use uuid::Uuid;

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct SearchProductsParams {
    search: Option<String>,
    category_id: Option<String>,
    status: Option<String>,
    page: Option<i32>,
    page_size: Option<i32>,
}

pub(crate) async fn search_products(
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
                return api_problem(AppError::single_validation(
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
