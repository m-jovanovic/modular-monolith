package io.orbit.modules.inventory.application.purchaseorders.create;

import io.orbit.common.application.IDateTimeProvider;
import io.orbit.common.application.ValidationSupport;
import io.orbit.common.domain.Result;
import io.orbit.modules.inventory.domain.abstractions.IInventoryUnitOfWork;
import io.orbit.modules.inventory.domain.purchaseorders.IPurchaseOrderRepository;
import io.orbit.modules.inventory.domain.purchaseorders.PurchaseOrder;
import io.orbit.modules.inventory.domain.stock.IStockRepository;
import io.orbit.modules.inventory.domain.stock.InventoryErrors;
import io.orbit.modules.inventory.domain.stock.StockItem;
import java.util.List;
import java.util.UUID;

public record CreatePurchaseOrderHandler(IPurchaseOrderRepository orders, IStockRepository stock,
                                         IDateTimeProvider clock, IInventoryUnitOfWork uow) {
    public Result<UUID> handle(CreatePurchaseOrder cmd) {
        String supplier = cmd.supplier() == null ? "" : cmd.supplier().strip();
        var err = ValidationSupport.create().notEmptyUuid("ProductId", cmd.productId())
                .notBlank("Supplier", supplier).maxCodePoints("Supplier", supplier, 120)
                .greaterThanZero("Quantity", cmd.quantity()).maxValue("Quantity", cmd.quantity(), 1_000_000).build();
        if (err.isPresent()) {
            return Result.failure(err.get());
        }
        return uow.inTransaction(() -> {
            StockItem item = stock.getByProductIdsForUpdate(List.of(cmd.productId())).get(cmd.productId());
            if (item == null) {
                return Result.failure(InventoryErrors.stockItemNotFound(cmd.productId()));
            }
            if (item.isDiscontinued()) {
                return Result.failure(PurchaseOrder.DISCONTINUED);
            }
            PurchaseOrder order = PurchaseOrder.open(item.productId(), supplier, cmd.quantity(), clock.utcNow());
            orders.insert(order);
            return Result.success(order.id());
        });
    }
}
