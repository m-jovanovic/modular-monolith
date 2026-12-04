use std::sync::Arc;

use axum::extract::{Extension, Query, State};
use axum::http::StatusCode;
use axum::response::{IntoResponse, Response};
use axum::Json;
use orbit_common_domain::AppError;
use orbit_common_presentation::{api_problem, require_permission, AuthOutcome};
use orbit_inventory_application::InventoryModuleApi;
use serde::Deserialize;
use uuid::Uuid;

use crate::permissions::PERM_READ_INVENTORY;

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct MovementsQueryParams {
    product_id: Option<String>,
    limit: Option<i32>,
}

pub(crate) async fn get_stock_movements(
    State(api): State<Arc<InventoryModuleApi>>,
    auth: Option<Extension<AuthOutcome>>,
    Query(params): Query<MovementsQueryParams>,
) -> Response {
    if let Err(resp) = require_permission(auth.as_ref().map(|e| &e.0), PERM_READ_INVENTORY) {
        return resp;
    }
    let product_id = match params
        .product_id
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        Some(raw) => match Uuid::parse_str(raw) {
            Ok(id) => Some(id),
            Err(_) => {
                return api_problem(AppError::single_validation(
                    "ProductId.Invalid",
                    "Invalid productId UUID parameter.",
                ))
            }
        },
        None => None,
    };

    match api
        .get_stock_movements(product_id, params.limit.unwrap_or(50))
        .await
    {
        Ok(list) => (StatusCode::OK, Json(list)).into_response(),
        Err(err) => api_problem(err),
    }
}
