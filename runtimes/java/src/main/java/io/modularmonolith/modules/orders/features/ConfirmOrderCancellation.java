package io.modularmonolith.modules.orders.features;

import io.modularmonolith.common.AppException;
import io.modularmonolith.common.Clock;
import io.modularmonolith.common.domain.Result;
import io.modularmonolith.common.eventbus.IIntegrationEventHandler;
import io.modularmonolith.modules.orders.database.OrdersDb;
import io.modularmonolith.modules.shipments.contracts.OrderCancellationAcceptedIntegrationEvent;
import java.util.UUID;
import java.util.function.Function;

/** The ConfirmOrderCancellation use case: completes a cancellation Shipments accepted. */
public final class ConfirmOrderCancellation {
    private ConfirmOrderCancellation() {
    }

    public static record ConfirmOrderCancellationCommand(UUID orderId) {
    }

    /** Runs under the order's row lock, like every other change to the order. */
    public static final class ConfirmOrderCancellationCommandHandler {
        private final Clock clock;
        private final OrdersDb uow;

        public ConfirmOrderCancellationCommandHandler(Clock clock, OrdersDb uow) {
            this.clock = clock;
            this.uow = uow;
        }

        public Result<Void> handle(ConfirmOrderCancellationCommand cmd) {
            return uow.inTransaction(() -> {
                uow.getOrderForUpdate(cmd.orderId()).ifPresent(o -> {
                    o.confirmCancellation(clock.utcNow());
                    uow.update(o);
                });
                return Result.success();
            });
        }
    }

    public static final class OrderCancellationAcceptedIntegrationEventHandler
            implements IIntegrationEventHandler<OrderCancellationAcceptedIntegrationEvent> {
        private final Function<ConfirmOrderCancellationCommand, Result<Void>> handler;

        public OrderCancellationAcceptedIntegrationEventHandler(
                Function<ConfirmOrderCancellationCommand, Result<Void>> handler) {
            this.handler = handler;
        }

        @Override
        public Class<OrderCancellationAcceptedIntegrationEvent> eventType() {
            return OrderCancellationAcceptedIntegrationEvent.class;
        }

        @Override
        public void handle(OrderCancellationAcceptedIntegrationEvent ev) {
            Result<Void> r = handler.apply(new ConfirmOrderCancellationCommand(ev.orderId()));
            if (r.isFailure()) {
                throw new AppException("ConfirmOrderCancellationCommand", r.error());
            }
        }
    }
}
