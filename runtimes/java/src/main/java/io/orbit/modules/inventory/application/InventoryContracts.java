package io.orbit.modules.inventory.application;

import io.orbit.common.application.ICommand;
import io.orbit.common.application.IQuery;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public final class InventoryContracts {
    private InventoryContracts() {
    }

    public record StockItemResponse(
            UUID id,
            UUID productId,
            String sku,
            String productName,
            int quantityOnHand,
            int quantityReserved,
            int availableQuantity,
            int reorderThreshold,
            boolean isLowStock,
            boolean isDiscontinued,
            Instant updatedAtUtc) {
    }

    public record StockMovementResponse(
            UUID id,
            UUID productId,
            String sku,
            String movementType,
            int quantityDelta,
            String reference,
            Instant occurredAtUtc) {
    }

    public record ProvisionStockItemCommand(
            UUID productId,
            String sku,
            String productName,
            int initialQuantity,
            int reorderThreshold) implements ICommand<Void> {
    }

    public record RestockItemCommand(UUID productId, int quantity, String reference) implements ICommand<Void> {
    }

    public record AdjustStockCommand(
            UUID productId,
            int quantityDelta,
            Integer reorderThreshold,
            String reason) implements ICommand<Void> {
    }

    public record ReserveOrderStockLine(UUID productId, String sku, String productName, int quantity) {
    }

    public record ReserveOrderStockCommand(
            UUID orderId,
            String orderNumber,
            String recipientName,
            String shippingStreet,
            String shippingCity,
            String shippingCountry,
            String shippingPostalCode,
            List<ReserveOrderStockLine> lines) implements ICommand<Void> {
    }

    public record ReleaseOrderStockCommand(UUID orderId, String orderNumber) implements ICommand<Void> {
    }

    public record CommitDispatchedStockCommand(UUID orderId, String shipmentNumber) implements ICommand<Void> {
    }

    public record MarkStockDiscontinuedCommand(UUID productId) implements ICommand<Void> {
    }

    public record GetStockItemsQuery(boolean lowStockOnly) implements IQuery<List<StockItemResponse>> {
    }

    public record GetStockByProductQuery(UUID productId) implements IQuery<StockItemResponse> {
    }

    public record GetStockMovementsQuery(UUID productId, int limit) implements IQuery<List<StockMovementResponse>> {
    }

    public interface IInventoryReadQueries {
        List<StockItemResponse> findStockItems(boolean lowStockOnly);

        Optional<StockItemResponse> findStockByProductId(UUID productId);

        List<StockMovementResponse> findMovements(UUID productId, int limit);
    }
}
