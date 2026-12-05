package io.modularmonolith.modules.orders.features;

import io.modularmonolith.common.application.ICommand;
import io.modularmonolith.common.application.IDateTimeProvider;
import io.modularmonolith.common.application.IIntegrationEventHandler;
import io.modularmonolith.common.application.AppException;
import io.modularmonolith.common.domain.Result;
import io.modularmonolith.modules.orders.database.OrderRepository;
import io.modularmonolith.modules.orders.database.OrdersDb;
import io.modularmonolith.modules.shipments.contracts.ShipmentDispatchedIntegrationEvent;
import java.util.UUID;
import java.util.function.Function;

/** The MarkOrderShipped use case: its request types, handler, endpoint and event handlers. */
public final class MarkOrderShipped {
    private MarkOrderShipped() {
    }

    public static record MarkOrderShippedCommand(UUID orderId, String carrier, String trackingCode) implements ICommand<Void> {
    }

    public static final class MarkOrderShippedCommandHandler {
        private final OrderRepository orderRepo;
        private final IDateTimeProvider clock;
        private final OrdersDb uow;

        public MarkOrderShippedCommandHandler(
                OrderRepository orderRepo,
                IDateTimeProvider clock,
                OrdersDb uow) {
            this.orderRepo = orderRepo;
            this.clock = clock;
            this.uow = uow;
        }
        public Result<Void> handle(MarkOrderShippedCommand cmd) {
            return uow.inTransaction(() -> {
                orderRepo.getOrderById(cmd.orderId()).ifPresent(o -> {
                    o.markShipped(cmd.carrier(), cmd.trackingCode(), clock.utcNow());
                    orderRepo.update(o);
                });
                return Result.success();
            });
        }
    }

    public static final class ShipmentDispatchedIntegrationEventHandler
            implements IIntegrationEventHandler<ShipmentDispatchedIntegrationEvent> {
        private final Function<MarkOrderShippedCommand, Result<Void>> handler;

        public ShipmentDispatchedIntegrationEventHandler(Function<MarkOrderShippedCommand, Result<Void>> handler) {
            this.handler = handler;
        }

        @Override
        public Class<ShipmentDispatchedIntegrationEvent> eventType() {
            return ShipmentDispatchedIntegrationEvent.class;
        }

        @Override
        public void handle(ShipmentDispatchedIntegrationEvent ev) {
            Result<Void> r = handler.apply(new MarkOrderShippedCommand(ev.orderId(), ev.carrier(), ev.trackingCode()));
            if (r.isFailure()) {
                throw new AppException("MarkOrderShippedCommand", r.error());
            }
        }
    }
}
