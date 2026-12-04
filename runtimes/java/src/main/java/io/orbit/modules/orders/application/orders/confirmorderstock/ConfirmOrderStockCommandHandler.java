package io.orbit.modules.orders.application.orders.confirmorderstock;

import io.orbit.common.application.ICommandHandler;
import io.orbit.common.application.IDateTimeProvider;
import io.orbit.common.domain.Result;
import io.orbit.modules.orders.domain.abstractions.IOrdersUnitOfWork;
import io.orbit.modules.orders.domain.orders.IOrderRepository;

public final class ConfirmOrderStockCommandHandler implements ICommandHandler<ConfirmOrderStockCommand, Void> {
    private final IOrderRepository orderRepo;
    private final IDateTimeProvider clock;
    private final IOrdersUnitOfWork uow;

    public ConfirmOrderStockCommandHandler(
            IOrderRepository orderRepo,
            IDateTimeProvider clock,
            IOrdersUnitOfWork uow) {
        this.orderRepo = orderRepo;
        this.clock = clock;
        this.uow = uow;
    }

    @Override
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
