package io.orbit.modules.inventory.application.purchaseorders.receive;

import io.orbit.common.application.IDateTimeProvider;
import io.orbit.common.application.ValidationSupport;
import io.orbit.common.domain.Result;
import io.orbit.modules.inventory.domain.abstractions.IInventoryUnitOfWork;
import io.orbit.modules.inventory.domain.purchaseorders.IPurchaseOrderRepository;
import io.orbit.modules.inventory.domain.purchaseorders.PurchaseOrder;
import io.orbit.modules.inventory.domain.stock.IStockRepository;
import io.orbit.modules.inventory.domain.stock.InventoryErrors;
import io.orbit.modules.inventory.domain.stock.StockItem;
import io.orbit.modules.inventory.domain.stock.StockMovement;
import java.time.Instant;
import java.util.List;

public record ReceivePurchaseOrderHandler(IPurchaseOrderRepository orders, IStockRepository stock,
                                          IDateTimeProvider clock, IInventoryUnitOfWork uow) {
    public Result<Void> handle(ReceivePurchaseOrder cmd) {
        String reference = cmd.receiptReference() == null ? "" : cmd.receiptReference().strip();
        var err = ValidationSupport.create().notBlank("ReceiptReference", reference).maxCodePoints("ReceiptReference", reference, 100)
                .greaterThanZero("Quantity", cmd.quantity()).maxValue("Quantity", cmd.quantity(), 1_000_000).build();
        if (err.isPresent()) {
            return Result.failure(err.get());
        }
        return uow.inTransaction(() -> {
            var locked = orders.lock(cmd.orderId());
            if (locked.isEmpty()) {
                return Result.failure(PurchaseOrder.NOT_FOUND);
            }
            PurchaseOrder order = locked.get();
            var prior = orders.receiptQuantity(order.id(), reference);
            if (prior.isPresent()) {
                return prior.get() == cmd.quantity() ? Result.success() : Result.failure(PurchaseOrder.REFERENCE_CONFLICT);
            }
            Instant now = clock.utcNow();
            Result<PurchaseOrder> received = order.receive(cmd.quantity(), now);
            if (received.isFailure()) {
                return Result.failure(received.error());
            }
            StockItem item = stock.getByProductIdsForUpdate(List.of(order.productId())).get(order.productId());
            if (item == null) {
                return Result.failure(InventoryErrors.stockItemNotFound(order.productId()));
            }
            if (item.isDiscontinued()) {
                return Result.failure(PurchaseOrder.DISCONTINUED);
            }
            if (item.quantityOnHand() > Integer.MAX_VALUE - cmd.quantity()) {
                return Result.failure(PurchaseOrder.STOCK_LIMIT);
            }
            Result<StockMovement> movement = item.restock(cmd.quantity(), reference, now);
            if (movement.isFailure()) {
                return Result.failure(movement.error());
            }
            stock.updateStockItem(item);
            stock.insertMovement(movement.value());
            orders.recordReceipt(order.id(), reference, cmd.quantity());
            orders.update(received.value());
            return Result.success();
        });
    }
}
