package io.modularmonolith.modules.inventory.database;

/** The purchase order numbers are null for a caller who may not read purchase orders. */
public record InventoryOverviewResponse(
        long quantityOnHand,
        long quantityReserved,
        long availableQuantity,
        Integer outstandingPurchaseOrderCount,
        Long quantityOnOrder) {
}
