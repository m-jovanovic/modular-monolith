package io.orbit.modules.inventory.application;

import io.orbit.common.application.IDomainEventHandler;
import io.orbit.common.application.IEventBus;
import io.orbit.common.application.IIntegrationEventHandler;
import io.orbit.common.application.OrbitException;
import io.orbit.common.domain.Result;
import io.orbit.modules.catalog.integrationevents.ProductDiscontinuedIntegrationEvent;
import io.orbit.modules.catalog.integrationevents.ProductPublishedIntegrationEvent;
import io.orbit.modules.inventory.application.InventoryContracts.CommitDispatchedStockCommand;
import io.orbit.modules.inventory.application.InventoryContracts.MarkStockDiscontinuedCommand;
import io.orbit.modules.inventory.application.InventoryContracts.ProvisionStockItemCommand;
import io.orbit.modules.inventory.application.InventoryContracts.ReleaseOrderStockCommand;
import io.orbit.modules.inventory.application.InventoryContracts.ReserveOrderStockCommand;
import io.orbit.modules.inventory.application.InventoryContracts.ReserveOrderStockLine;
import io.orbit.modules.inventory.domain.InventoryDomainTypes.LowStockDetectedDomainEvent;
import io.orbit.modules.inventory.domain.InventoryDomainTypes.OrderStockRejectedDomainEvent;
import io.orbit.modules.inventory.domain.InventoryDomainTypes.OrderStockReservedDomainEvent;
import io.orbit.modules.inventory.integrationevents.LowStockDetectedIntegrationEvent;
import io.orbit.modules.inventory.integrationevents.OrderStockRejectedIntegrationEvent;
import io.orbit.modules.inventory.integrationevents.OrderStockReservedIntegrationEvent;
import io.orbit.modules.inventory.integrationevents.ReservedOrderLineContract;
import io.orbit.modules.orders.integrationevents.OrderCancelledIntegrationEvent;
import io.orbit.modules.orders.integrationevents.OrderPlacedIntegrationEvent;
import io.orbit.modules.shipments.integrationevents.ShipmentDispatchedIntegrationEvent;
import java.util.List;

public final class InventoryEventHandlers {
    private InventoryEventHandlers() {
    }

    public static List<IDomainEventHandler<?>> domainHandlers(IEventBus bus) {
        IDomainEventHandler<OrderStockReservedDomainEvent> onReserved = new IDomainEventHandler<>() {
            @Override
            public Class<OrderStockReservedDomainEvent> eventType() {
                return OrderStockReservedDomainEvent.class;
            }

            @Override
            public void handle(OrderStockReservedDomainEvent ev) {
                List<ReservedOrderLineContract> lines = ev.reservedItems().stream()
                        .map(i -> new ReservedOrderLineContract(i.productId(), i.sku(), i.productName(), i.quantity()))
                        .toList();
                bus.publish(new OrderStockReservedIntegrationEvent(
                        ev.id(), ev.occurredOnUtc(), ev.orderId(), ev.orderNumber(), ev.recipientName(),
                        ev.shippingStreet(), ev.shippingCity(), ev.shippingCountry(), ev.shippingPostalCode(), lines));
            }
        };

        IDomainEventHandler<OrderStockRejectedDomainEvent> onRejected = new IDomainEventHandler<>() {
            @Override
            public Class<OrderStockRejectedDomainEvent> eventType() {
                return OrderStockRejectedDomainEvent.class;
            }

            @Override
            public void handle(OrderStockRejectedDomainEvent ev) {
                bus.publish(new OrderStockRejectedIntegrationEvent(
                        ev.id(), ev.occurredOnUtc(), ev.orderId(), ev.orderNumber(), ev.reason()));
            }
        };

        IDomainEventHandler<LowStockDetectedDomainEvent> onLowStock = new IDomainEventHandler<>() {
            @Override
            public Class<LowStockDetectedDomainEvent> eventType() {
                return LowStockDetectedDomainEvent.class;
            }

            @Override
            public void handle(LowStockDetectedDomainEvent ev) {
                bus.publish(new LowStockDetectedIntegrationEvent(
                        ev.id(), ev.occurredOnUtc(), ev.productId(), ev.sku(), ev.productName(),
                        ev.availableQuantity(), ev.reorderThreshold()));
            }
        };

        return List.of(onReserved, onRejected, onLowStock);
    }

    public static final class ProductPublishedHandler implements IIntegrationEventHandler<ProductPublishedIntegrationEvent> {
        private final InventoryApplicationFacade facade;

        public ProductPublishedHandler(InventoryApplicationFacade facade) {
            this.facade = facade;
        }

        @Override
        public Class<ProductPublishedIntegrationEvent> eventType() {
            return ProductPublishedIntegrationEvent.class;
        }

        @Override
        public void handle(ProductPublishedIntegrationEvent ev) {
            Result<Void> r = facade.provisionStockItem(new ProvisionStockItemCommand(
                    ev.productId(), ev.sku(), ev.name(), ev.initialStockQuantity(), ev.reorderThreshold()));
            if (r.isFailure()) {
                throw new OrbitException("ProvisionStockItemCommand", r.error());
            }
        }
    }

    public static final class ProductDiscontinuedHandler implements IIntegrationEventHandler<ProductDiscontinuedIntegrationEvent> {
        private final InventoryApplicationFacade facade;

        public ProductDiscontinuedHandler(InventoryApplicationFacade facade) {
            this.facade = facade;
        }

        @Override
        public Class<ProductDiscontinuedIntegrationEvent> eventType() {
            return ProductDiscontinuedIntegrationEvent.class;
        }

        @Override
        public void handle(ProductDiscontinuedIntegrationEvent ev) {
            Result<Void> r = facade.markDiscontinued(new MarkStockDiscontinuedCommand(ev.productId()));
            if (r.isFailure()) {
                throw new OrbitException("MarkStockDiscontinuedCommand", r.error());
            }
        }
    }

    public static final class OrderPlacedHandler implements IIntegrationEventHandler<OrderPlacedIntegrationEvent> {
        private final InventoryApplicationFacade facade;

        public OrderPlacedHandler(InventoryApplicationFacade facade) {
            this.facade = facade;
        }

        @Override
        public Class<OrderPlacedIntegrationEvent> eventType() {
            return OrderPlacedIntegrationEvent.class;
        }

        @Override
        public void handle(OrderPlacedIntegrationEvent ev) {
            List<ReserveOrderStockLine> lines = ev.items().stream()
                    .map(i -> new ReserveOrderStockLine(i.productId(), i.sku(), i.productName(), i.quantity()))
                    .toList();
            Result<Void> r = facade.reserveOrderStock(new ReserveOrderStockCommand(
                    ev.orderId(), ev.orderNumber(), ev.customerName(),
                    ev.shippingStreet(), ev.shippingCity(), ev.shippingCountry(), ev.shippingPostalCode(), lines));
            if (r.isFailure()) {
                throw new OrbitException("ReserveOrderStockCommand", r.error());
            }
        }
    }

    public static final class OrderCancelledHandler implements IIntegrationEventHandler<OrderCancelledIntegrationEvent> {
        private final InventoryApplicationFacade facade;

        public OrderCancelledHandler(InventoryApplicationFacade facade) {
            this.facade = facade;
        }

        @Override
        public Class<OrderCancelledIntegrationEvent> eventType() {
            return OrderCancelledIntegrationEvent.class;
        }

        @Override
        public void handle(OrderCancelledIntegrationEvent ev) {
            Result<Void> r = facade.releaseOrderStock(new ReleaseOrderStockCommand(ev.orderId(), ev.orderNumber()));
            if (r.isFailure()) {
                throw new OrbitException("ReleaseOrderStockCommand", r.error());
            }
        }
    }

    public static final class ShipmentDispatchedHandler implements IIntegrationEventHandler<ShipmentDispatchedIntegrationEvent> {
        private final InventoryApplicationFacade facade;

        public ShipmentDispatchedHandler(InventoryApplicationFacade facade) {
            this.facade = facade;
        }

        @Override
        public Class<ShipmentDispatchedIntegrationEvent> eventType() {
            return ShipmentDispatchedIntegrationEvent.class;
        }

        @Override
        public void handle(ShipmentDispatchedIntegrationEvent ev) {
            Result<Void> r = facade.commitDispatchedStock(new CommitDispatchedStockCommand(ev.orderId(), ev.shipmentNumber()));
            if (r.isFailure()) {
                throw new OrbitException("CommitDispatchedStockCommand", r.error());
            }
        }
    }
}
