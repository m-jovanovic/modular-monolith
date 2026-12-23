package io.modularmonolith.modules.orders.features

import io.modularmonolith.common.domain.Done
import io.modularmonolith.common.domain.Result
import io.modularmonolith.common.domain.getOrElse
import io.modularmonolith.common.domain.maxLength
import io.modularmonolith.common.domain.notEmpty
import io.modularmonolith.common.domain.validate
import io.modularmonolith.common.eventbus.EventBus
import io.modularmonolith.common.outbox.DomainEventHandler
import io.modularmonolith.common.web.ApiRoutes
import io.modularmonolith.common.web.toNoContent
import io.modularmonolith.modules.orders.contracts.OrderCancelledIntegrationEvent
import io.modularmonolith.modules.orders.database.OrdersDb
import io.modularmonolith.modules.orders.domain.OrderCancelledDomainEvent
import io.modularmonolith.modules.orders.domain.OrderErrors
import kotlinx.serialization.Serializable
import kotlin.time.Clock
import kotlin.uuid.Uuid

/** Asks for a cancellation. Shipments answers it, see [ConfirmOrderCancellation] and [MarkOrderFulfilmentStarted]. */
class CancelOrder(private val db: OrdersDb, private val clock: Clock) {
    @Serializable
    data class Command(val reason: String? = null)

    /** With a [customerId], an order of someone else is not found. */
    suspend fun handle(orderId: Uuid, customerId: Uuid?, command: Command): Result<Unit> {
        val reason = command.reason ?: "Cancelled via API"
        validate {
            field("OrderId", orderId).notEmpty()
            field("Reason", reason).maxLength(500)
        }?.let { return it }
        return db.transaction {
            val order = db.lockOrder(orderId, customerId) ?: return@transaction OrderErrors.notFound(orderId)
            order.cancel(reason, clock.now()).getOrElse { return@transaction it }
            db.update(order)
            Done
        }
    }
}

class OrderCancelledHandler(private val bus: EventBus) : DomainEventHandler<OrderCancelledDomainEvent> {
    override suspend fun handle(event: OrderCancelledDomainEvent) = bus.publish(
        with(event) { OrderCancelledIntegrationEvent(id, occurredOnUtc, orderId, orderNumber, reason) },
    )
}

fun ApiRoutes.cancelOrder(useCase: CancelOrder) = post("/api/orders/{id}/cancel", permission = "orders:create") {
    val command = bodyOr<CancelOrder.Command?>(null) ?: CancelOrder.Command()
    useCase.handle(uuid("id"), user.orderScope(), command).toNoContent()
}
