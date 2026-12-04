pub mod abstractions;
pub mod module_api;
pub mod movements;
pub mod purchase_orders;
pub use purchase_orders::get_purchase_orders::PurchaseOrderResponse;
pub mod reservations;
pub mod stock;

pub use abstractions::{InventoryReadRepository, InventoryRepository};
pub use module_api::InventoryModuleApi;
pub use movements::get_stock_movements::{GetStockMovementsHandler, StockMovementResponse};
pub use reservations::commit_dispatched_stock::{
    CommitDispatchedStockHandler, ShipmentDispatchedIntegrationEventHandler,
};
pub use reservations::release_order_stock::{
    OrderCancelledIntegrationEventHandler, ReleaseOrderStockHandler,
};
pub use reservations::reserve_order_stock::{
    OrderPlacedIntegrationEventHandler, OrderStockRejectedDomainEventHandler,
    OrderStockReservedDomainEventHandler, ReserveOrderStockCommand, ReserveOrderStockHandler,
    ReserveOrderStockLine,
};
pub use stock::adjust_stock::{
    AdjustStockCommand, AdjustStockHandler, LowStockDetectedDomainEventHandler,
};
pub use stock::get_stock_by_product::GetStockByProductHandler;
pub use stock::get_stock_items::{GetStockItemsHandler, StockItemResponse};
pub use stock::mark_stock_discontinued::{
    MarkStockDiscontinuedHandler, ProductDiscontinuedIntegrationEventHandler,
};
pub use stock::provision_stock_item::{
    ProductPublishedIntegrationEventHandler, ProvisionStockItemHandler,
};
pub use stock::restock_item::{RestockItemCommand, RestockItemHandler};
