package io.orbit.modules.orders.features;

import io.orbit.common.application.ICommand;
import io.orbit.common.application.IDateTimeProvider;
import io.orbit.common.application.IIntegrationEventHandler;
import io.orbit.common.application.OrbitException;
import io.orbit.common.domain.Result;
import io.orbit.modules.inventory.contracts.OrderStockReservedIntegrationEvent;
import io.orbit.modules.orders.database.OrderRepository;
import io.orbit.modules.orders.database.OrdersDb;
import java.util.UUID;
import java.util.function.Function;

/** The ConfirmOrderStock use case: its request types, handler, endpoint and event handlers. */
public final class ConfirmOrderStock {
    private ConfirmOrderStock() {
    }

    public static record ConfirmOrderStockCommand(UUID orderId) implements ICommand<Void> {
    }

    public static final class ConfirmOrderStockCommandHandler {
        private final OrderRepository orderRepo;
        private final IDateTimeProvider clock;
        private final OrdersDb uow;

        public ConfirmOrderStockCommandHandler(
                OrderRepository orderRepo,
                IDateTimeProvider clock,
                OrdersDb uow) {
            this.orderRepo = orderRepo;
            this.clock = clock;
            this.uow = uow;
        }
        public Result<Void> handle(ConfirmOrderStockCommand cmd) {
            return uow.inTransaction(() -> {
                orderRepo.getOrderById(cmd.orderId()).ifPresent(o -> {
                    o.confirmStock(clock.utcNow());
                    orderRepo.update(o);
                });
                return Result.success();
            });
        }
    }

    public static final class OrderStockReservedIntegrationEventHandler
            implements IIntegrationEventHandler<OrderStockReservedIntegrationEvent> {
        private final Function<ConfirmOrderStockCommand, Result<Void>> handler;

        public OrderStockReservedIntegrationEventHandler(Function<ConfirmOrderStockCommand, Result<Void>> handler) {
            this.handler = handler;
        }

        @Override
        public Class<OrderStockReservedIntegrationEvent> eventType() {
            return OrderStockReservedIntegrationEvent.class;
        }

        @Override
        public void handle(OrderStockReservedIntegrationEvent ev) {
            Result<Void> r = handler.apply(new ConfirmOrderStockCommand(ev.orderId()));
            if (r.isFailure()) {
                throw new OrbitException("ConfirmOrderStockCommand", r.error());
            }
        }
    }
}
