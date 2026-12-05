package io.modularmonolith.modules.inventory.features;

import io.modularmonolith.common.application.IDateTimeProvider;
import io.modularmonolith.common.application.ValidationSupport;
import io.modularmonolith.common.domain.Result;
import io.modularmonolith.common.presentation.ApiResults;
import io.modularmonolith.common.presentation.RequirePermission;
import io.modularmonolith.modules.inventory.database.InventoryDb;
import io.modularmonolith.modules.inventory.database.PurchaseOrderRepository;
import io.modularmonolith.modules.inventory.database.StockRepository;
import io.modularmonolith.modules.inventory.domain.purchaseorders.PurchaseOrder;
import io.modularmonolith.modules.inventory.domain.stock.InventoryErrors;
import io.modularmonolith.modules.inventory.domain.stock.StockItem;
import io.modularmonolith.modules.inventory.domain.stock.StockMovement;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/** The ReceivePurchaseOrder use case: its request types, handler, endpoint and event handlers. */
public final class ReceivePurchaseOrder {
    private ReceivePurchaseOrder() {
    }

    public static record ReceivePurchaseOrderCommand(UUID orderId, int quantity, String receiptReference) {
    }

    public static record ReceivePurchaseOrderHandler(PurchaseOrderRepository orders, StockRepository stock,
                                              IDateTimeProvider clock, InventoryDb uow) {
        public Result<Void> handle(ReceivePurchaseOrderCommand cmd) {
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

    @RestController
    public static final class ReceivePurchaseOrderEndpoint {
        private final ReceivePurchaseOrderHandler receivePurchaseOrder;

        public ReceivePurchaseOrderEndpoint(ReceivePurchaseOrderHandler receivePurchaseOrder) {
            this.receivePurchaseOrder = receivePurchaseOrder;
        }

        public record ReceiptBody(JsonNode quantity, JsonNode receiptReference) {
        }

        @PostMapping("/api/inventory/purchase-orders/{id}/receive")
        @RequirePermission("inventory:modify")
        public ResponseEntity<Object> receive(@PathVariable UUID id, @RequestBody ReceiptBody body) {
            return ApiResults.noContent(receivePurchaseOrder.handle(new ReceivePurchaseOrderCommand(
                    id, PurchaseOrderPayload.quantity(body.quantity()), PurchaseOrderPayload.text(body.receiptReference()))));
        }
    }
}
