mod permissions;
mod shipments;

use std::sync::Arc;

use axum::routing::{get, post};
use axum::Router;
use orbit_shipments_application::ShipmentsModuleApi;

pub fn shipments_router(api: Arc<ShipmentsModuleApi>) -> Router {
    Router::new()
        .route("/api/shipments", get(shipments::get_shipments))
        .route("/api/shipments/{id}", get(shipments::get_shipment_by_id))
        .route(
            "/api/shipments/{id}/start-picking",
            post(shipments::start_picking),
        )
        .route("/api/shipments/{id}/pack", post(shipments::mark_packed))
        .route(
            "/api/shipments/{id}/dispatch",
            post(shipments::dispatch_shipment),
        )
        .route(
            "/api/shipments/{id}/deliver",
            post(shipments::confirm_delivery),
        )
        .with_state(api)
}
