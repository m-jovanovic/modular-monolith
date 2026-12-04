pub mod abstractions;
pub mod module_api;
pub mod shipments;

pub use abstractions::{ShipmentsReadRepository, ShipmentsRepository};
pub use module_api::ShipmentsModuleApi;
pub use shipments::cancel_shipment_by_order::{
    CancelShipmentByOrderHandler, OrderCancelledIntegrationEventHandler,
};
pub use shipments::confirm_shipment_delivery::{
    ConfirmShipmentDeliveryHandler, ShipmentDeliveredDomainEventHandler,
};
pub use shipments::create_shipment_for_order::{
    CreateShipmentForOrderCommand, CreateShipmentForOrderHandler,
    OrderStockReservedIntegrationEventHandler,
};
pub use shipments::dispatch_shipment::{
    DispatchShipmentCommand, DispatchShipmentHandler, ShipmentDispatchedDomainEventHandler,
};
pub use shipments::get_shipment_by_id::GetShipmentByIdHandler;
pub use shipments::get_shipments::{GetShipmentsHandler, ShipmentItemResponse, ShipmentResponse};
pub use shipments::mark_shipment_packed::MarkShipmentPackedHandler;
pub use shipments::start_shipment_picking::StartShipmentPickingHandler;
