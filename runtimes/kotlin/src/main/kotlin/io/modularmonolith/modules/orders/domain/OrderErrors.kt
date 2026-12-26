package io.modularmonolith.modules.orders.domain

import io.modularmonolith.common.domain.DomainError
import io.modularmonolith.common.domain.Money
import kotlin.uuid.Uuid

object OrderErrors {
    val emptyOrder = DomainError.Problem("Orders.EmptyItems", "An order must contain at least one line item.")
    val mixedCurrencies =
        DomainError.Problem("Orders.MixedCurrencies", "All items in an order must share the same currency.")
    val amountTooLarge =
        DomainError.Problem("Orders.AmountTooLarge", "A line total or the order total exceeds ${Money.MAX}.")
    val fulfilmentStarted = DomainError.Conflict(
        "Orders.FulfilmentStarted",
        "The warehouse has started picking this order, so it can no longer be cancelled.",
    )

    fun notFound(id: Uuid) = DomainError.NotFound("Orders.NotFound", "Order '$id' was not found.")

    fun customerNotFound(id: Uuid) =
        DomainError.NotFound("Orders.CustomerNotFound", "Customer '$id' has not been registered in Orders.")

    fun productUnavailable(id: Uuid) =
        DomainError.Problem("Orders.ProductUnavailable", "Product '$id' is not active in the catalog.")

    fun cannotCancel(status: OrderStatus) =
        DomainError.Conflict("Orders.CannotCancel", "Order in status '$status' cannot be cancelled.")
}
