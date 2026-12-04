mod orders;
mod permissions;

use std::sync::Arc;

use axum::routing::{get, post};
use axum::Router;
use orbit_orders_application::OrdersModuleApi;

pub fn orders_router(api: Arc<OrdersModuleApi>) -> Router {
    Router::new()
        .route("/api/orders", get(orders::get_orders).post(orders::place_order))
        .route("/api/orders/overview", get(orders::get_orders_overview))
        .route("/api/orders/{id}", get(orders::get_order_by_id))
        .route("/api/orders/{id}/cancel", post(orders::cancel_order))
        .with_state(api)
}
