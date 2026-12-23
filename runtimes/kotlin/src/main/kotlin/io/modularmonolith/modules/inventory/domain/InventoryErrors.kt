package io.modularmonolith.modules.inventory.domain

import io.modularmonolith.common.domain.DomainError
import kotlin.uuid.Uuid

object InventoryErrors {
    val invalidQuantity = DomainError.Problem("Inventory.InvalidQuantity", "Stock quantity must be positive.")
    val discontinuedRestock =
        DomainError.Problem("Inventory.DiscontinuedProduct", "Cannot restock a discontinued product.")
    val stockCapacityExceeded =
        DomainError.Conflict("Inventory.StockCapacityExceeded", "Stock on hand would exceed its capacity.")
    val negativeOnHand = DomainError.Problem(
        "Inventory.NegativeOnHand", "Stock adjustment cannot reduce available stock below zero.",
    )

    fun stockItemNotFound(productId: Uuid) = DomainError.NotFound(
        "Inventory.StockItemNotFound", "Stock item for product '$productId' was not found.",
    )

    fun insufficientStock(sku: String, requested: Int, available: Int) = DomainError.Conflict(
        "Inventory.InsufficientStock",
        "Insufficient available stock for SKU '$sku': requested $requested, available $available.",
    )
}

object PurchaseOrderErrors {
    val notFound = DomainError.NotFound("Inventory.PurchaseOrderNotFound", "Purchase order was not found.")
    val discontinued = DomainError.Conflict("Inventory.ProductDiscontinued", "This product is discontinued.")
    val closed = DomainError.Conflict("Inventory.PurchaseOrderClosed", "The purchase order is closed.")
    val overReceipt = DomainError.Conflict("Inventory.OverReceipt", "Quantity exceeds the outstanding balance.")
    val receiptConflict = DomainError.Conflict(
        "Inventory.ReceiptConflict", "This receipt reference was used for a different quantity.",
    )
    val stockCapacityExceeded =
        DomainError.Conflict("Inventory.StockCapacityExceeded", "Receipt would exceed stock capacity.")
}
