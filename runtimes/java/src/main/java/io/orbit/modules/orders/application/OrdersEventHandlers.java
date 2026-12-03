package io.orbit.modules.orders.application;

import io.orbit.common.application.IDomainEventHandler;
import io.orbit.common.application.IEventBus;
import io.orbit.common.application.IIntegrationEventHandler;
import io.orbit.common.application.OrbitException;
import io.orbit.common.domain.Result;
import io.orbit.modules.inventory.integrationevents.OrderStockRejectedIntegrationEvent;
import io.orbit.modules.inventory.integrationevents.OrderStockReservedIntegrationEvent;
import io.orbit.modules.orders.application.OrdersContracts.UpsertCustomerCommand;
import io.orbit.modules.orders.domain.OrdersDomainTypes.OrderCancelledDomainEvent;
import io.orbit.modules.orders.domain.OrdersDomainTypes.OrderPlacedDomainEvent;
import io.orbit.modules.orders.integrationevents.OrderCancelledIntegrationEvent;
import io.orbit.modules.orders.integrationevents.OrderPlacedIntegrationEvent;
import io.orbit.modules.orders.integrationevents.OrderPlacedIntegrationEvent.OrderLineItemContract;
import io.orbit.modules.shipments.integrationevents.ShipmentDeliveredIntegrationEvent;
import io.orbit.modules.shipments.integrationevents.ShipmentDispatchedIntegrationEvent;
import io.orbit.modules.users.integrationevents.UserProfileUpdatedIntegrationEvent;
import io.orbit.modules.users.integrationevents.UserRegisteredIntegrationEvent;
import java.util.List;

public final class OrdersEventHandlers {
    private OrdersEventHandlers() {
    }

    public static List<IDomainEventHandler<?>> domainHandlers(IEventBus bus) {
        IDomainEventHandler<OrderPlacedDomainEvent> onPlaced = new IDomainEventHandler<>() {
            @Override
            public Class<OrderPlacedDomainEvent> eventType() {
                return OrderPlacedDomainEvent.class;
            }

            @Override
            public void handle(OrderPlacedDomainEvent ev) {
                List<OrderLineItemContract> items = ev.items().stream()
                        .map(i -> new OrderLineItemContract(
                                i.productId(), i.sku(), i.productName(), i.quantity(), i.unitPrice()))
                        .toList();
                bus.publish(new OrderPlacedIntegrationEvent(
                        ev.id(), ev.occurredOnUtc(), ev.orderId(), ev.orderNumber(),
                        ev.customerId(), ev.customerName(), ev.customerEmail(),
                        ev.shippingStreet(), ev.shippingCity(), ev.shippingCountry(), ev.shippingPostalCode(),
                        items));
            }
        };

        IDomainEventHandler<OrderCancelledDomainEvent> onCancelled = new IDomainEventHandler<>() {
            @Override
            public Class<OrderCancelledDomainEvent> eventType() {
                return OrderCancelledDomainEvent.class;
            }

            @Override
            public void handle(OrderCancelledDomainEvent ev) {
                bus.publish(new OrderCancelledIntegrationEvent(
                        ev.id(), ev.occurredOnUtc(), ev.orderId(), ev.orderNumber(), ev.reason()));
            }
        };

        return List.of(onPlaced, onCancelled);
    }

    public static final class UserRegisteredHandler implements IIntegrationEventHandler<UserRegisteredIntegrationEvent> {
        private final OrdersApplicationFacade facade;

        public UserRegisteredHandler(OrdersApplicationFacade facade) {
            this.facade = facade;
        }

        @Override
        public Class<UserRegisteredIntegrationEvent> eventType() {
            return UserRegisteredIntegrationEvent.class;
        }

        @Override
        public void handle(UserRegisteredIntegrationEvent ev) {
            Result<Void> r = facade.upsertCustomer(new UpsertCustomerCommand(
                    ev.userId(), ev.email(), ev.firstName(), ev.lastName()));
            if (r.isFailure()) {
                throw new OrbitException("UpsertCustomerCommand", r.error());
            }
        }
    }

    public static final class UserProfileUpdatedHandler implements IIntegrationEventHandler<UserProfileUpdatedIntegrationEvent> {
        private final OrdersApplicationFacade facade;

        public UserProfileUpdatedHandler(OrdersApplicationFacade facade) {
            this.facade = facade;
        }

        @Override
        public Class<UserProfileUpdatedIntegrationEvent> eventType() {
            return UserProfileUpdatedIntegrationEvent.class;
        }

        @Override
        public void handle(UserProfileUpdatedIntegrationEvent ev) {
            Result<Void> r = facade.updateCustomerName(ev.userId(), ev.firstName(), ev.lastName());
            if (r.isFailure()) {
                throw new OrbitException("UpdateCustomerName", r.error());
            }
        }
    }

    public static final class OrderStockReservedHandler implements IIntegrationEventHandler<OrderStockReservedIntegrationEvent> {
        private final OrdersApplicationFacade facade;

        public OrderStockReservedHandler(OrdersApplicationFacade facade) {
            this.facade = facade;
        }

        @Override
        public Class<OrderStockReservedIntegrationEvent> eventType() {
            return OrderStockReservedIntegrationEvent.class;
        }

        @Override
        public void handle(OrderStockReservedIntegrationEvent ev) {
            Result<Void> r = facade.confirmStock(ev.orderId());
            if (r.isFailure()) {
                throw new OrbitException("ConfirmOrderStockCommand", r.error());
            }
        }
    }

    public static final class OrderStockRejectedHandler implements IIntegrationEventHandler<OrderStockRejectedIntegrationEvent> {
        private final OrdersApplicationFacade facade;

        public OrderStockRejectedHandler(OrdersApplicationFacade facade) {
            this.facade = facade;
        }

        @Override
        public Class<OrderStockRejectedIntegrationEvent> eventType() {
            return OrderStockRejectedIntegrationEvent.class;
        }

        @Override
        public void handle(OrderStockRejectedIntegrationEvent ev) {
            Result<Void> r = facade.rejectStock(ev.orderId(), ev.reason());
            if (r.isFailure()) {
                throw new OrbitException("RejectOrderStockCommand", r.error());
            }
        }
    }

    public static final class ShipmentDispatchedHandler implements IIntegrationEventHandler<ShipmentDispatchedIntegrationEvent> {
        private final OrdersApplicationFacade facade;

        public ShipmentDispatchedHandler(OrdersApplicationFacade facade) {
            this.facade = facade;
        }

        @Override
        public Class<ShipmentDispatchedIntegrationEvent> eventType() {
            return ShipmentDispatchedIntegrationEvent.class;
        }

        @Override
        public void handle(ShipmentDispatchedIntegrationEvent ev) {
            Result<Void> r = facade.markShipped(ev.orderId(), ev.carrier(), ev.trackingCode());
            if (r.isFailure()) {
                throw new OrbitException("MarkOrderShippedCommand", r.error());
            }
        }
    }

    public static final class ShipmentDeliveredHandler implements IIntegrationEventHandler<ShipmentDeliveredIntegrationEvent> {
        private final OrdersApplicationFacade facade;

        public ShipmentDeliveredHandler(OrdersApplicationFacade facade) {
            this.facade = facade;
        }

        @Override
        public Class<ShipmentDeliveredIntegrationEvent> eventType() {
            return ShipmentDeliveredIntegrationEvent.class;
        }

        @Override
        public void handle(ShipmentDeliveredIntegrationEvent ev) {
            Result<Void> r = facade.markDelivered(ev.orderId());
            if (r.isFailure()) {
                throw new OrbitException("MarkOrderDeliveredCommand", r.error());
            }
        }
    }
}
