use std::sync::Arc;

use axum::extract::{Extension, State};
use axum::http::StatusCode;
use axum::response::{IntoResponse, Response};
use orbit_catalog_application::{CatalogModuleApi, UpdateProductDetailsCommand};
use orbit_common_presentation::{
    api_problem, parse_uuid_param, require_permission, ApiJson, AuthOutcome, RawIdPath,
};
use serde::Deserialize;

use crate::permissions::PERM_MODIFY_CATALOG;

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct UpdateProductDetailsRequest {
    #[serde(default)]
    name: String,
    description: Option<String>,
    weight_grams: i32,
}

pub(crate) async fn update_product_details(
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
