use std::sync::Arc;

use axum::extract::{Extension, State};
use axum::http::{header, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::Json;
use orbit_catalog_application::{CatalogModuleApi, CreateCategoryCommand};
use orbit_common_presentation::{api_problem, require_permission, ApiJson, AuthOutcome};
use serde::Deserialize;

use crate::permissions::PERM_MODIFY_CATALOG;

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct CreateCategoryRequest {
    #[serde(default)]
    slug: String,
    #[serde(default)]
    name: String,
    description: Option<String>,
}

pub(crate) async fn create_category(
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
