use std::sync::Arc;

use async_trait::async_trait;
use orbit_common_event_bus::TypedIntegrationEventHandler;
use orbit_inventory_integration_events::{
    OrderStockRejectedIntegrationEvent, OrderStockReservedIntegrationEvent,
};
use orbit_orders_application::OrdersModuleApi;
use orbit_shipments_integration_events::{
    ShipmentDeliveredIntegrationEvent, ShipmentDispatchedIntegrationEvent,
};
use orbit_users_integration_events::{
    UserProfileUpdatedIntegrationEvent, UserRegisteredIntegrationEvent,
};

pub(crate) struct UserRegisteredConsumer {
    pub(crate) api: Arc<OrdersModuleApi>,
}

#[async_trait]
impl TypedIntegrationEventHandler<UserRegisteredIntegrationEvent> for UserRegisteredConsumer {
    async fn handle(&self, event: UserRegisteredIntegrationEvent) -> Result<(), String> {
        self.api
            .handle_user_registered(event)
            .await
            .map_err(|e| e.to_string())
    }
}

pub(crate) struct UserProfileUpdatedConsumer {
    pub(crate) api: Arc<OrdersModuleApi>,
}

#[async_trait]
impl TypedIntegrationEventHandler<UserProfileUpdatedIntegrationEvent>
    for UserProfileUpdatedConsumer
{
    async fn handle(&self, event: UserProfileUpdatedIntegrationEvent) -> Result<(), String> {
        self.api
            .handle_user_profile_updated(event)
            .await
            .map_err(|e| e.to_string())
    }
}

pub(crate) struct OrderStockReservedConsumer {
    pub(crate) api: Arc<OrdersModuleApi>,
}

#[async_trait]
impl TypedIntegrationEventHandler<OrderStockReservedIntegrationEvent>
    for OrderStockReservedConsumer
{
    async fn handle(&self, event: OrderStockReservedIntegrationEvent) -> Result<(), String> {
        self.api
            .handle_order_stock_reserved(event)
            .await
            .map_err(|e| e.to_string())
    }
}

pub(crate) struct OrderStockRejectedConsumer {
    pub(crate) api: Arc<OrdersModuleApi>,
}

#[async_trait]
impl TypedIntegrationEventHandler<OrderStockRejectedIntegrationEvent>
    for OrderStockRejectedConsumer
{
    async fn handle(&self, event: OrderStockRejectedIntegrationEvent) -> Result<(), String> {
        self.api
            .handle_order_stock_rejected(event)
            .await
            .map_err(|e| e.to_string())
    }
}

pub(crate) struct ShipmentDispatchedOrdersConsumer {
    pub(crate) api: Arc<OrdersModuleApi>,
}

#[async_trait]
impl TypedIntegrationEventHandler<ShipmentDispatchedIntegrationEvent>
    for ShipmentDispatchedOrdersConsumer
{
    async fn handle(&self, event: ShipmentDispatchedIntegrationEvent) -> Result<(), String> {
        self.api
            .handle_shipment_dispatched(event)
            .await
            .map_err(|e| e.to_string())
    }
}

pub(crate) struct ShipmentDeliveredOrdersConsumer {
    pub(crate) api: Arc<OrdersModuleApi>,
}

#[async_trait]
impl TypedIntegrationEventHandler<ShipmentDeliveredIntegrationEvent>
    for ShipmentDeliveredOrdersConsumer
{
    async fn handle(&self, event: ShipmentDeliveredIntegrationEvent) -> Result<(), String> {
        self.api
            .handle_shipment_delivered(event)
            .await
            .map_err(|e| e.to_string())
    }
}
