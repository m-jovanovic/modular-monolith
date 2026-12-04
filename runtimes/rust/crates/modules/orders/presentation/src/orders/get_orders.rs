use std::sync::Arc;

use axum::extract::{Extension, Query, State};
use axum::http::StatusCode;
use axum::response::{IntoResponse, Response};
use axum::Json;
use orbit_common_presentation::{api_problem, require_permission, AuthOutcome};
use orbit_orders_application::{GetOrdersQuery, OrdersModuleApi};
use serde::Deserialize;

use crate::permissions::{PERM_MANAGE_ORDERS, PERM_READ_ORDERS};

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct GetOrdersParams {
    mine_only: Option<bool>,
    status: Option<String>,
    page: Option<i32>,
    page_size: Option<i32>,
}

pub(crate) async fn get_orders(
    State(api): State<Arc<OrdersModuleApi>>,
    auth: Option<Extension<AuthOutcome>>,
    Query(params): Query<GetOrdersParams>,
) -> Response {
    let principal = match require_permission(auth.as_ref().map(|e| &e.0), PERM_READ_ORDERS) {
        Ok(p) => p,
        Err(resp) => return resp,
    };

    let can_manage_all = principal.has_permission(PERM_MANAGE_ORDERS);
    let filter_customer_id = if params.mine_only == Some(true) || !can_manage_all {
        Some(principal.user_id)
    } else {
        None
    };

    match api
        .get_orders(GetOrdersQuery {
            customer_id: filter_customer_id,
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
