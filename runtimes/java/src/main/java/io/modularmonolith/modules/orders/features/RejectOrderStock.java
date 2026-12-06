package io.modularmonolith.modules.orders.features;

import io.modularmonolith.common.application.ICommand;
import io.modularmonolith.common.application.IDateTimeProvider;
import io.modularmonolith.common.application.IIntegrationEventHandler;
import io.modularmonolith.common.application.AppException;
import io.modularmonolith.common.domain.Result;
import io.modularmonolith.modules.inventory.contracts.OrderStockRejectedIntegrationEvent;
import io.modularmonolith.modules.orders.database.OrderRepository;
import io.modularmonolith.modules.orders.database.OrdersDb;
import java.util.UUID;
import java.util.function.Function;

/** The RejectOrderStock use case: its request types, handler, endpoint and event handlers. */
public final class RejectOrderStock {
    private RejectOrderStock() {
    }

    public static final class OrderStockRejectedIntegrationEventHandler
            implements IIntegrationEventHandler<OrderStockRejectedIntegrationEvent> {
        private final Function<RejectOrderStockCommand, Result<Void>> handler;

        public OrderStockRejectedIntegrationEventHandler(Function<RejectOrderStockCommand, Result<Void>> handler) {
            this.handler = handler;
        }

        @Override
        public Class<OrderStockRejectedIntegrationEvent> eventType() {
            return OrderStockRejectedIntegrationEvent.class;
        }

        @Override
        public void handle(OrderStockRejectedIntegrationEvent ev) {
            Result<Void> r = handler.apply(new RejectOrderStockCommand(ev.orderId(), ev.reason()));
            if (r.isFailure()) {
                throw new AppException("RejectOrderStockCommand", r.error());
            }
        }
    }

    public static record RejectOrderStockCommand(UUID orderId, String reason) implements ICommand<Void> {
    }

    public static final class RejectOrderStockCommandHandler {
        private final OrderRepository orderRepo;
        private final IDateTimeProvider clock;
        private final OrdersDb uow;

        public RejectOrderStockCommandHandler(
                OrderRepository orderRepo,
                IDateTimeProvider clock,
                OrdersDb uow) {
            this.orderRepo = orderRepo;
            this.clock = clock;
            this.uow = uow;
        }
        public Result<Void> handle(RejectOrderStockCommand cmd) {
            return uow.inTransaction(() -> {
                orderRepo.getOrderById(cmd.orderId()).ifPresent(o -> {
                    o.rejectNoStock(cmd.reason(), clock.utcNow());
                    orderRepo.update(o);
                });
                return Result.success();
            });
        }
    }
}
