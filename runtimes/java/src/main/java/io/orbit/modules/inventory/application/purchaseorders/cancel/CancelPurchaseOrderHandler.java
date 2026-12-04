package io.orbit.modules.inventory.application.purchaseorders.cancel;

import io.orbit.common.application.IDateTimeProvider;
import io.orbit.common.domain.Result;
import io.orbit.modules.inventory.domain.abstractions.IInventoryUnitOfWork;
import io.orbit.modules.inventory.domain.purchaseorders.IPurchaseOrderRepository;
import io.orbit.modules.inventory.domain.purchaseorders.PurchaseOrder;
import java.util.UUID;

public record CancelPurchaseOrderHandler(IPurchaseOrderRepository orders, IDateTimeProvider clock, IInventoryUnitOfWork uow) {
    public Result<Void> handle(UUID id) {
        return uow.inTransaction(() -> {
            var locked = orders.lock(id);
            if (locked.isEmpty()) {
                return Result.failure(PurchaseOrder.NOT_FOUND);
            }
            PurchaseOrder order = locked.get();
            if (order.status() == PurchaseOrder.Status.Cancelled) {
                return Result.success();
            }
            Result<PurchaseOrder> cancelled = order.cancel(clock.utcNow());
            if (cancelled.isFailure()) {
                return Result.failure(cancelled.error());
            }
            orders.update(cancelled.value());
            return Result.success();
        });
    }
}
