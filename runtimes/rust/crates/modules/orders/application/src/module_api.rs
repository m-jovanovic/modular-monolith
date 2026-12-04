use std::sync::Arc;

use chrono::{DateTime, Utc};
use orbit_catalog_public_api::CatalogPublicApi;
use orbit_common_application::{DateTimeProvider, EventBus, PagedList};
use orbit_common_domain::OrbitResult;
use orbit_inventory_integration_events::{
    OrderStockRejectedIntegrationEvent, OrderStockReservedIntegrationEvent,
};
use orbit_orders_domain::{OrderCancelledDomainEvent, OrderPlacedDomainEvent};
use orbit_shipments_integration_events::{
    ShipmentDeliveredIntegrationEvent, ShipmentDispatchedIntegrationEvent,
};
use orbit_users_integration_events::{
    UserProfileUpdatedIntegrationEvent, UserRegisteredIntegrationEvent,
};
use uuid::Uuid;

use crate::abstractions::{OrdersReadRepository, OrdersRepository};
use crate::customers::update_customer_profile::UserProfileUpdatedIntegrationEventHandler;
use crate::customers::upsert_customer::{
    UpsertCustomerHandler, UserRegisteredIntegrationEventHandler,
};
use crate::orders::cancel_order::{CancelOrderHandler, OrderCancelledDomainEventHandler};
use crate::orders::confirm_order_stock::{
    ConfirmOrderStockHandler, OrderStockReservedIntegrationEventHandler,
};
use crate::orders::get_order_by_id::{GetOrderByIdHandler, OrderResponse};
use crate::orders::get_orders::{GetOrdersHandler, GetOrdersQuery};
use crate::orders::get_orders_overview::{GetOrdersOverviewHandler, OrdersOverviewResponse};
use crate::orders::mark_order_delivered::{
    MarkOrderDeliveredHandler, ShipmentDeliveredIntegrationEventHandler,
};
use crate::orders::mark_order_shipped::{
    MarkOrderShippedHandler, ShipmentDispatchedIntegrationEventHandler,
};
use crate::orders::place_order::{
    OrderPlacedDomainEventHandler, PlaceOrderCommand, PlaceOrderHandler,
};
use crate::orders::reject_order_stock::{
    OrderStockRejectedIntegrationEventHandler, RejectOrderStockHandler,
};

pub struct OrdersModuleApi {
    repo: Arc<dyn OrdersRepository>,
    read_repo: Arc<dyn OrdersReadRepository>,
    catalog_public_api: Arc<dyn CatalogPublicApi>,
    clock: Arc<dyn DateTimeProvider>,
    event_bus: Arc<dyn EventBus>,
}

impl OrdersModuleApi {
    pub fn new(
        repo: Arc<dyn OrdersRepository>,
        read_repo: Arc<dyn OrdersReadRepository>,
        catalog_public_api: Arc<dyn CatalogPublicApi>,
        clock: Arc<dyn DateTimeProvider>,
        event_bus: Arc<dyn EventBus>,
    ) -> Self {
        Self {
            repo,
            read_repo,
            catalog_public_api,
            clock,
            event_bus,
        }
    }

    pub async fn upsert_customer(
        &self,
        customer_id: Uuid,
        email: &str,
        first_name: &str,
        last_name: &str,
    ) -> OrbitResult<()> {
        UpsertCustomerHandler::handle(
            self.repo.as_ref(),
            self.clock.as_ref(),
            customer_id,
            email,
            first_name,
            last_name,
        )
        .await
    }

    pub async fn place_order(&self, cmd: PlaceOrderCommand) -> OrbitResult<Uuid> {
        PlaceOrderHandler::handle(
            self.repo.as_ref(),
            self.catalog_public_api.as_ref(),
            self.clock.as_ref(),
            cmd,
        )
        .await
    }

    pub async fn cancel_order(&self, order_id: Uuid, reason: &str, owner: Option<Uuid>) -> OrbitResult<()> {
        CancelOrderHandler::handle(self.repo.as_ref(), self.clock.as_ref(), order_id, reason, owner).await
    }

    pub async fn confirm_order_stock(&self, order_id: Uuid) -> OrbitResult<()> {
        ConfirmOrderStockHandler::handle(self.repo.as_ref(), self.clock.as_ref(), order_id).await
    }

    pub async fn reject_order_stock(&self, order_id: Uuid, reason: &str) -> OrbitResult<()> {
        RejectOrderStockHandler::handle(self.repo.as_ref(), self.clock.as_ref(), order_id, reason)
            .await
    }

    pub async fn mark_order_shipped(
        &self,
        order_id: Uuid,
        carrier: &str,
        tracking_code: &str,
    ) -> OrbitResult<()> {
        MarkOrderShippedHandler::handle(
            self.repo.as_ref(),
            self.clock.as_ref(),
            order_id,
            carrier,
            tracking_code,
        )
        .await
    }

    pub async fn mark_order_delivered(&self, order_id: Uuid) -> OrbitResult<()> {
        MarkOrderDeliveredHandler::handle(self.repo.as_ref(), self.clock.as_ref(), order_id).await
    }

    pub async fn get_order_by_id(&self, order_id: Uuid, owner: Option<Uuid>) -> OrbitResult<OrderResponse> {
        GetOrderByIdHandler::handle(self.read_repo.as_ref(), order_id, owner).await
    }

    pub async fn get_orders(&self, query: GetOrdersQuery) -> OrbitResult<PagedList<OrderResponse>> {
        GetOrdersHandler::handle(self.read_repo.as_ref(), query).await
    }

    pub async fn get_overview(&self, customer_id: Option<Uuid>) -> OrbitResult<OrdersOverviewResponse> {
        GetOrdersOverviewHandler::handle(self.read_repo.as_ref(), customer_id).await
    }

    // Domain Event Handlers (Outbox -> EventBus)
    pub async fn on_order_placed_domain_event(
        &self,
        event_id: Uuid,
        occurred_on_utc: DateTime<Utc>,
        ev: OrderPlacedDomainEvent,
    ) -> OrbitResult<()> {
        OrderPlacedDomainEventHandler::handle(
            self.event_bus.as_ref(),
            event_id,
            occurred_on_utc,
            ev,
        )
        .await
    }

    pub async fn on_order_cancelled_domain_event(
        &self,
        event_id: Uuid,
        occurred_on_utc: DateTime<Utc>,
        ev: OrderCancelledDomainEvent,
    ) -> OrbitResult<()> {
        OrderCancelledDomainEventHandler::handle(
            self.event_bus.as_ref(),
            event_id,
            occurred_on_utc,
            ev,
        )
        .await
    }

    // Inbound Integration Event Handlers
    pub async fn handle_user_registered(
        &self,
        ev: UserRegisteredIntegrationEvent,
    ) -> OrbitResult<()> {
        UserRegisteredIntegrationEventHandler::handle(self.repo.as_ref(), self.clock.as_ref(), ev)
            .await
    }

    pub async fn handle_user_profile_updated(
        &self,
        ev: UserProfileUpdatedIntegrationEvent,
    ) -> OrbitResult<()> {
        UserProfileUpdatedIntegrationEventHandler::handle(self.repo.as_ref(), ev).await
    }

    pub async fn handle_order_stock_reserved(
        &self,
        ev: OrderStockReservedIntegrationEvent,
    ) -> OrbitResult<()> {
        OrderStockReservedIntegrationEventHandler::handle(
            self.repo.as_ref(),
            self.clock.as_ref(),
            ev,
        )
        .await
    }

    pub async fn handle_order_stock_rejected(
        &self,
        ev: OrderStockRejectedIntegrationEvent,
    ) -> OrbitResult<()> {
        OrderStockRejectedIntegrationEventHandler::handle(
            self.repo.as_ref(),
            self.clock.as_ref(),
            ev,
        )
        .await
    }

    pub async fn handle_shipment_dispatched(
        &self,
        ev: ShipmentDispatchedIntegrationEvent,
    ) -> OrbitResult<()> {
        ShipmentDispatchedIntegrationEventHandler::handle(
            self.repo.as_ref(),
            self.clock.as_ref(),
            ev,
        )
        .await
    }

    pub async fn handle_shipment_delivered(
        &self,
        ev: ShipmentDeliveredIntegrationEvent,
    ) -> OrbitResult<()> {
        ShipmentDeliveredIntegrationEventHandler::handle(
            self.repo.as_ref(),
            self.clock.as_ref(),
            ev,
        )
        .await
    }
}
