package io.orbit.modules.orders.application.orders.cancelorder;

import io.orbit.common.application.ICommandHandler;
import io.orbit.common.application.IDateTimeProvider;
import io.orbit.common.application.ValidationSupport;
import io.orbit.common.domain.Result;
import io.orbit.common.domain.ValidationDomainError;
import io.orbit.modules.orders.domain.abstractions.IOrdersUnitOfWork;
import io.orbit.modules.orders.domain.orders.IOrderRepository;
import io.orbit.modules.orders.domain.orders.Order;
import io.orbit.modules.orders.domain.orders.OrderErrors;
import java.util.Optional;

public final class CancelOrderCommandHandler implements ICommandHandler<CancelOrderCommand, Void> {
    private final IOrderRepository orderRepo;
    private final IDateTimeProvider clock;
    private final IOrdersUnitOfWork uow;

    public CancelOrderCommandHandler(
            IOrderRepository orderRepo,
            IDateTimeProvider clock,
            IOrdersUnitOfWork uow) {
        this.orderRepo = orderRepo;
        this.clock = clock;
        this.uow = uow;
    }

    @Override
    public Result<Void> handle(CancelOrderCommand cmd) {
        String reason = cmd.reason() != null ? cmd.reason() : "Cancelled via API";
        Optional<ValidationDomainError> err = ValidationSupport.create()
                .notEmptyUuid("OrderId", cmd.orderId())
                .maxLength("Reason", reason, 500)
                .build();
        if (err.isPresent()) {
            return Result.failure(err.get());
        }
        return uow.inTransaction(() -> {
            Optional<Order> opt = orderRepo.getOrderById(cmd.orderId());
            if (opt.isEmpty() || (cmd.customerId() != null && !cmd.customerId().equals(opt.get().customerId()))) {
                return Result.failure(OrderErrors.notFound(cmd.orderId()));
            }
            Order order = opt.get();
            Result<Void> res = order.cancel(reason, clock.utcNow());
            if (res.isFailure()) {
                return res;
            }
            orderRepo.update(order);
            return Result.success();
        });
    }
}
