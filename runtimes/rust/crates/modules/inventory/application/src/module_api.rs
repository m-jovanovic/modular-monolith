use std::sync::Arc;

use chrono::{DateTime, Utc};
use orbit_catalog_integration_events::{
    ProductDiscontinuedIntegrationEvent, ProductPublishedIntegrationEvent,
};
use orbit_common_application::{DateTimeProvider, EventBus};
use orbit_common_domain::OrbitResult;
use orbit_inventory_domain::{
    LowStockDetectedDomainEvent, OrderStockRejectedDomainEvent, OrderStockReservedDomainEvent,
};
use orbit_orders_integration_events::{OrderCancelledIntegrationEvent, OrderPlacedIntegrationEvent};
use orbit_shipments_integration_events::ShipmentDispatchedIntegrationEvent;
use uuid::Uuid;

use crate::abstractions::{InventoryReadRepository, InventoryRepository};
use crate::movements::get_stock_movements::{GetStockMovementsHandler, StockMovementResponse};
use crate::reservations::commit_dispatched_stock::{
    CommitDispatchedStockHandler, ShipmentDispatchedIntegrationEventHandler,
};
use crate::reservations::release_order_stock::{
    OrderCancelledIntegrationEventHandler, ReleaseOrderStockHandler,
};
use crate::reservations::reserve_order_stock::{
    OrderPlacedIntegrationEventHandler, OrderStockRejectedDomainEventHandler,
    OrderStockReservedDomainEventHandler, ReserveOrderStockCommand, ReserveOrderStockHandler,
};
use crate::stock::adjust_stock::{
    AdjustStockCommand, AdjustStockHandler, LowStockDetectedDomainEventHandler,
};
use crate::stock::get_stock_by_product::GetStockByProductHandler;
use crate::stock::get_stock_items::{GetStockItemsHandler, StockItemResponse};
use crate::stock::mark_stock_discontinued::{
    MarkStockDiscontinuedHandler, ProductDiscontinuedIntegrationEventHandler,
};
use crate::stock::provision_stock_item::{
    ProductPublishedIntegrationEventHandler, ProvisionStockItemHandler,
};
use crate::stock::restock_item::{RestockItemCommand, RestockItemHandler};

pub struct InventoryModuleApi {
    repo: Arc<dyn InventoryRepository>,
    read_repo: Arc<dyn InventoryReadRepository>,
    clock: Arc<dyn DateTimeProvider>,
    event_bus: Arc<dyn EventBus>,
}

impl InventoryModuleApi {
    pub fn new(
        repo: Arc<dyn InventoryRepository>,
        read_repo: Arc<dyn InventoryReadRepository>,
        clock: Arc<dyn DateTimeProvider>,
        event_bus: Arc<dyn EventBus>,
    ) -> Self {
        Self {
            repo,
            read_repo,
            clock,
            event_bus,
        }
    }

    pub async fn open_purchase_order(&self, product_id: Uuid, supplier: &str, quantity: i32) -> OrbitResult<Uuid> {
        crate::purchase_orders::open_purchase_order::handle(self.repo.as_ref(), self.clock.as_ref(), product_id, supplier, quantity).await
    }

    pub async fn receive_purchase_order(&self, id: Uuid, quantity: i32, reference: &str) -> OrbitResult<()> {
        crate::purchase_orders::receive_purchase_order::handle(self.repo.as_ref(), self.clock.as_ref(), id, quantity, reference).await
    }

    pub async fn cancel_purchase_order(&self, id: Uuid) -> OrbitResult<()> {
        crate::purchase_orders::cancel_purchase_order::handle(self.repo.as_ref(), self.clock.as_ref(), id).await
    }

    pub async fn get_purchase_orders(&self) -> OrbitResult<Vec<crate::PurchaseOrderResponse>> {
        crate::purchase_orders::get_purchase_orders::handle(self.read_repo.as_ref()).await
    }

    pub async fn provision_stock_item(
        &self,
        product_id: Uuid,
        sku: &str,
        product_name: &str,
        initial_quantity: i32,
        reorder_threshold: i32,
    ) -> OrbitResult<()> {
        ProvisionStockItemHandler::handle(
            self.repo.as_ref(),
            self.clock.as_ref(),
            product_id,
            sku,
            product_name,
            initial_quantity,
            reorder_threshold,
        )
        .await
    }

    pub async fn restock_item(&self, cmd: RestockItemCommand) -> OrbitResult<()> {
        RestockItemHandler::handle(self.repo.as_ref(), self.clock.as_ref(), cmd).await
    }

    pub async fn adjust_stock(&self, cmd: AdjustStockCommand) -> OrbitResult<()> {
        AdjustStockHandler::handle(self.repo.as_ref(), self.clock.as_ref(), cmd).await
    }

    pub async fn mark_stock_discontinued(&self, product_id: Uuid) -> OrbitResult<()> {
        MarkStockDiscontinuedHandler::handle(self.repo.as_ref(), self.clock.as_ref(), product_id)
            .await
    }

    pub async fn reserve_order_stock(&self, cmd: ReserveOrderStockCommand) -> OrbitResult<()> {
        ReserveOrderStockHandler::handle(self.repo.as_ref(), self.clock.as_ref(), cmd).await
    }

    pub async fn release_order_stock(
        &self,
        order_id: Uuid,
        order_number: &str,
    ) -> OrbitResult<()> {
        ReleaseOrderStockHandler::handle(
            self.repo.as_ref(),
            self.clock.as_ref(),
            order_id,
            order_number,
        )
        .await
    }

    pub async fn commit_dispatched_stock(
        &self,
        order_id: Uuid,
        shipment_number: &str,
    ) -> OrbitResult<()> {
        CommitDispatchedStockHandler::handle(
            self.repo.as_ref(),
            self.clock.as_ref(),
            order_id,
            shipment_number,
        )
        .await
    }

    pub async fn get_stock_items(&self, low_stock_only: bool) -> OrbitResult<Vec<StockItemResponse>> {
        GetStockItemsHandler::handle(self.read_repo.as_ref(), low_stock_only).await
    }

    pub async fn get_stock_by_product(&self, product_id: Uuid) -> OrbitResult<StockItemResponse> {
        GetStockByProductHandler::handle(self.read_repo.as_ref(), product_id).await
    }

    pub async fn get_stock_movements(
        &self,
        product_id: Option<Uuid>,
        limit: i32,
    ) -> OrbitResult<Vec<StockMovementResponse>> {
        GetStockMovementsHandler::handle(self.read_repo.as_ref(), product_id, limit).await
    }

    // Domain Event Handlers (Outbox -> EventBus)
    pub async fn on_order_stock_reserved_domain_event(
        &self,
        event_id: Uuid,
        occurred_on_utc: DateTime<Utc>,
        ev: OrderStockReservedDomainEvent,
    ) -> OrbitResult<()> {
        OrderStockReservedDomainEventHandler::handle(
            self.event_bus.as_ref(),
            event_id,
            occurred_on_utc,
            ev,
        )
        .await
    }

    pub async fn on_order_stock_rejected_domain_event(
        &self,
        event_id: Uuid,
        occurred_on_utc: DateTime<Utc>,
        ev: OrderStockRejectedDomainEvent,
    ) -> OrbitResult<()> {
        OrderStockRejectedDomainEventHandler::handle(
            self.event_bus.as_ref(),
            event_id,
            occurred_on_utc,
            ev,
        )
        .await
    }

    pub async fn on_low_stock_detected_domain_event(
        &self,
        event_id: Uuid,
        occurred_on_utc: DateTime<Utc>,
        ev: LowStockDetectedDomainEvent,
    ) -> OrbitResult<()> {
        LowStockDetectedDomainEventHandler::handle(
            self.event_bus.as_ref(),
            event_id,
            occurred_on_utc,
            ev,
        )
        .await
    }

    // Inbound Integration Event Handlers
    pub async fn handle_product_published(
        &self,
        ev: ProductPublishedIntegrationEvent,
    ) -> OrbitResult<()> {
        ProductPublishedIntegrationEventHandler::handle(self.repo.as_ref(), self.clock.as_ref(), ev)
            .await
    }

    pub async fn handle_product_discontinued(
        &self,
        ev: ProductDiscontinuedIntegrationEvent,
    ) -> OrbitResult<()> {
        ProductDiscontinuedIntegrationEventHandler::handle(
            self.repo.as_ref(),
            self.clock.as_ref(),
            ev,
        )
        .await
    }

    pub async fn handle_order_placed(&self, ev: OrderPlacedIntegrationEvent) -> OrbitResult<()> {
        OrderPlacedIntegrationEventHandler::handle(self.repo.as_ref(), self.clock.as_ref(), ev)
            .await
    }

    pub async fn handle_order_cancelled(
        &self,
        ev: OrderCancelledIntegrationEvent,
    ) -> OrbitResult<()> {
        OrderCancelledIntegrationEventHandler::handle(self.repo.as_ref(), self.clock.as_ref(), ev)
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
}
