package io.orbit.modules.inventory.features;

import io.orbit.common.application.IDateTimeProvider;
import io.orbit.common.domain.Result;
import io.orbit.common.presentation.ApiResults;
import io.orbit.common.presentation.RequirePermission;
import io.orbit.modules.inventory.database.InventoryDb;
import io.orbit.modules.inventory.database.PurchaseOrderRepository;
import io.orbit.modules.inventory.domain.purchaseorders.PurchaseOrder;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/** The CancelPurchaseOrder use case: its request types, handler, endpoint and event handlers. */
public final class CancelPurchaseOrder {
    private CancelPurchaseOrder() {
    }

    public static record CancelPurchaseOrderHandler(PurchaseOrderRepository orders, IDateTimeProvider clock, InventoryDb uow) {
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

    @RestController
    public static final class CancelPurchaseOrderEndpoint {
        private final CancelPurchaseOrderHandler cancelPurchaseOrder;

        public CancelPurchaseOrderEndpoint(CancelPurchaseOrderHandler cancelPurchaseOrder) {
            this.cancelPurchaseOrder = cancelPurchaseOrder;
        }

        @PostMapping("/api/inventory/purchase-orders/{id}/cancel")
        @RequirePermission("inventory:modify")
        public ResponseEntity<Object> cancel(@PathVariable UUID id) {
            return ApiResults.noContent(cancelPurchaseOrder.handle(id));
        }
    }
}
