pub mod abstractions;
pub mod customers;
pub mod module_api;
pub mod orders;

pub use abstractions::{OrdersReadRepository, OrdersRepository};
pub use customers::update_customer_profile::{
    UpdateCustomerProfileHandler, UserProfileUpdatedIntegrationEventHandler,
};
pub use customers::upsert_customer::{UpsertCustomerHandler, UserRegisteredIntegrationEventHandler};
pub use module_api::OrdersModuleApi;
pub use orders::cancel_order::{CancelOrderHandler, OrderCancelledDomainEventHandler};
pub use orders::confirm_order_stock::{
    ConfirmOrderStockHandler, OrderStockReservedIntegrationEventHandler,
};
pub use orders::get_order_by_id::{GetOrderByIdHandler, OrderItemResponse, OrderResponse};
pub use orders::get_orders::{GetOrdersHandler, GetOrdersQuery};
pub use orders::get_orders_overview::{GetOrdersOverviewHandler, OrdersOverviewResponse};
pub use orders::mark_order_delivered::{
    MarkOrderDeliveredHandler, ShipmentDeliveredIntegrationEventHandler,
};
pub use orders::mark_order_shipped::{
    MarkOrderShippedHandler, ShipmentDispatchedIntegrationEventHandler,
};
pub use orders::place_order::{
    OrderPlacedDomainEventHandler, PlaceOrderCommand, PlaceOrderHandler, PlaceOrderLineRequest,
};
pub use orders::reject_order_stock::{
    OrderStockRejectedIntegrationEventHandler, RejectOrderStockHandler,
};
