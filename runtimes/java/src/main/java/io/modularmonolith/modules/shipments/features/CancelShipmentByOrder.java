package io.modularmonolith.modules.shipments.features;

import io.modularmonolith.common.AppException;
import io.modularmonolith.common.Clock;
import io.modularmonolith.common.domain.Result;
import io.modularmonolith.common.eventbus.IEventBus;
import io.modularmonolith.common.eventbus.IIntegrationEventHandler;
import io.modularmonolith.common.outbox.IDomainEventHandler;
import io.modularmonolith.modules.orders.contracts.OrderCancelledIntegrationEvent;
import io.modularmonolith.modules.shipments.contracts.OrderCancellationAcceptedIntegrationEvent;
import io.modularmonolith.modules.shipments.database.ShipmentsDb;
import io.modularmonolith.modules.shipments.domain.shipments.OrderCancellation;
import io.modularmonolith.modules.shipments.domain.shipments.OrderCancellationAcceptedDomainEvent;
import io.modularmonolith.modules.shipments.domain.shipments.Shipment;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

/** The CancelShipmentByOrder use case: Shipments decides whether an order's cancellation is accepted. */
public final class CancelShipmentByOrder {
    private CancelShipmentByOrder() {
    }

    public static record CancelShipmentByOrderCommand(UUID orderId, String orderNumber) {
    }

    /**
     * Decides under the order's lock: accepted while the warehouse has not started on the order (a Pending shipment
     * is cancelled, and OrderCancellationAccepted tells Orders and Inventory), refused once picking started (nothing
     * changes: Orders learns from shipment-fulfilment-started that the order goes on).
     */
    public static final class CancelShipmentByOrderCommandHandler {
        private final Clock clock;
        private final ShipmentsDb uow;

        public CancelShipmentByOrderCommandHandler(Clock clock, ShipmentsDb uow) {
            this.clock = clock;
            this.uow = uow;
        }

        public Result<Void> handle(CancelShipmentByOrderCommand cmd) {
            return uow.inTransaction(() -> {
                uow.lockOrder(cmd.orderId());
                if (uow.isCancelled(cmd.orderId())) {
                    return Result.success();
                }
                Optional<Shipment> shipment = uow.getByOrderForUpdate(cmd.orderId());
                Optional<OrderCancellation> cancellation =
                        OrderCancellation.decide(cmd.orderId(), cmd.orderNumber(), shipment, clock.utcNow());
                if (cancellation.isEmpty()) {
                    return Result.success();
                }
                shipment.ifPresent(uow::update);
                uow.recordAcceptedCancellation(cancellation.get());
                return Result.success();
            });
        }
    }

    public static final class OrderCancelledIntegrationEventHandler
            implements IIntegrationEventHandler<OrderCancelledIntegrationEvent> {
        private final Function<CancelShipmentByOrderCommand, Result<Void>> handler;

        public OrderCancelledIntegrationEventHandler(Function<CancelShipmentByOrderCommand, Result<Void>> handler) {
            this.handler = handler;
        }

        @Override
        public Class<OrderCancelledIntegrationEvent> eventType() {
            return OrderCancelledIntegrationEvent.class;
        }

        @Override
        public void handle(OrderCancelledIntegrationEvent ev) {
            Result<Void> r = handler.apply(new CancelShipmentByOrderCommand(ev.orderId(), ev.orderNumber()));
            if (r.isFailure()) {
                throw new AppException("CancelShipmentByOrderCommand", r.error());
            }
        }
    }

    public static final class OrderCancellationAcceptedDomainEventHandler
            implements IDomainEventHandler<OrderCancellationAcceptedDomainEvent> {
        private final IEventBus eventBus;

        public OrderCancellationAcceptedDomainEventHandler(IEventBus eventBus) {
            this.eventBus = eventBus;
        }

        @Override
        public Class<OrderCancellationAcceptedDomainEvent> eventType() {
            return OrderCancellationAcceptedDomainEvent.class;
        }

        @Override
        public void handle(OrderCancellationAcceptedDomainEvent ev) {
            eventBus.publish(new OrderCancellationAcceptedIntegrationEvent(
                    ev.id(), ev.occurredOnUtc(), ev.orderId(), ev.orderNumber()));
        }
    }
}
