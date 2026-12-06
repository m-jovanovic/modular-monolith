package io.modularmonolith.modules.orders.features;

import io.modularmonolith.common.application.ICommand;
import io.modularmonolith.common.application.IDateTimeProvider;
import io.modularmonolith.common.application.IIntegrationEventHandler;
import io.modularmonolith.common.application.AppException;
import io.modularmonolith.common.domain.Result;
import io.modularmonolith.modules.orders.database.OrderRepository;
import io.modularmonolith.modules.orders.database.OrdersDb;
import io.modularmonolith.modules.shipments.contracts.ShipmentDeliveredIntegrationEvent;
import java.util.UUID;
import java.util.function.Function;

/** The MarkOrderDelivered use case: its request types, handler, endpoint and event handlers. */
public final class MarkOrderDelivered {
    private MarkOrderDelivered() {
    }

    public static record MarkOrderDeliveredCommand(UUID orderId) implements ICommand<Void> {
    }

    public static final class MarkOrderDeliveredCommandHandler {
        private final OrderRepository orderRepo;
        private final IDateTimeProvider clock;
        private final OrdersDb uow;

        public MarkOrderDeliveredCommandHandler(
                OrderRepository orderRepo,
                IDateTimeProvider clock,
                OrdersDb uow) {
            this.orderRepo = orderRepo;
            this.clock = clock;
            this.uow = uow;
        }
        public Result<Void> handle(MarkOrderDeliveredCommand cmd) {
            return uow.inTransaction(() -> {
                orderRepo.getOrderById(cmd.orderId()).ifPresent(o -> {
                    o.markDelivered(clock.utcNow());
                    orderRepo.update(o);
                });
                return Result.success();
            });
        }
    }

    public static final class ShipmentDeliveredIntegrationEventHandler
            implements IIntegrationEventHandler<ShipmentDeliveredIntegrationEvent> {
        private final Function<MarkOrderDeliveredCommand, Result<Void>> handler;

        public ShipmentDeliveredIntegrationEventHandler(Function<MarkOrderDeliveredCommand, Result<Void>> handler) {
            this.handler = handler;
        }

        @Override
        public Class<ShipmentDeliveredIntegrationEvent> eventType() {
            return ShipmentDeliveredIntegrationEvent.class;
        }

        @Override
        public void handle(ShipmentDeliveredIntegrationEvent ev) {
            Result<Void> r = handler.apply(new MarkOrderDeliveredCommand(ev.orderId()));
            if (r.isFailure()) {
                throw new AppException("MarkOrderDeliveredCommand", r.error());
            }
        }
    }
}
