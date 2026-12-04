package io.orbit.modules.orders.application.orders.markordershipped;

import io.orbit.common.application.ICommandHandler;
import io.orbit.common.application.IDateTimeProvider;
import io.orbit.common.domain.Result;
import io.orbit.modules.orders.domain.abstractions.IOrdersUnitOfWork;
import io.orbit.modules.orders.domain.orders.IOrderRepository;

public final class MarkOrderShippedCommandHandler implements ICommandHandler<MarkOrderShippedCommand, Void> {
    private final IOrderRepository orderRepo;
    private final IDateTimeProvider clock;
    private final IOrdersUnitOfWork uow;

    public MarkOrderShippedCommandHandler(
            IOrderRepository orderRepo,
            IDateTimeProvider clock,
            IOrdersUnitOfWork uow) {
        this.orderRepo = orderRepo;
        this.clock = clock;
        this.uow = uow;
    }

    @Override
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
