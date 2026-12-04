mod movements;
mod permissions;
mod purchase_orders;
mod stock;

use std::sync::Arc;

use axum::routing::{get, post, put};
use axum::Router;
use orbit_inventory_application::InventoryModuleApi;

pub fn inventory_router(api: Arc<InventoryModuleApi>) -> Router {
    Router::new()
        .route(
            "/api/inventory/purchase-orders", get(purchase_orders::get_purchase_orders).post(purchase_orders::open_purchase_order),
        )
        .route("/api/inventory/purchase-orders/{id}/receive", post(purchase_orders::receive_purchase_order))
        .route("/api/inventory/purchase-orders/{id}/cancel", post(purchase_orders::cancel_purchase_order))
        .route("/api/inventory/stock", get(stock::get_stock_items))
        .route(
            "/api/inventory/stock/{productId}",
            get(stock::get_stock_by_product),
        )
        .route(
            "/api/inventory/stock/{productId}/restock",
            post(stock::restock_item),
        )
        .route(
            "/api/inventory/stock/{productId}/adjust",
            put(stock::adjust_stock),
        )
        .route(
            "/api/inventory/movements",
            get(movements::get_stock_movements),
        )
        .with_state(api)
}
