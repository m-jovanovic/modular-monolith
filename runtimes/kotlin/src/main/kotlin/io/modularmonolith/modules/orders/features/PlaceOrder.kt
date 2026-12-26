package io.modularmonolith.modules.orders.features

import io.modularmonolith.common.database.recoverUniqueViolation
import io.modularmonolith.common.domain.Ok
import io.modularmonolith.common.domain.Result
import io.modularmonolith.common.domain.atMost
import io.modularmonolith.common.domain.getOrElse
import io.modularmonolith.common.domain.greaterThan
import io.modularmonolith.common.domain.maxCodePoints
import io.modularmonolith.common.domain.maxLength
import io.modularmonolith.common.domain.notBlank
import io.modularmonolith.common.domain.notEmpty
import io.modularmonolith.common.domain.validate
import io.modularmonolith.common.eventbus.EventBus
import io.modularmonolith.common.outbox.DomainEventHandler
import io.modularmonolith.common.web.ApiRoutes
import io.modularmonolith.common.web.created
import io.modularmonolith.common.web.toReply
import io.modularmonolith.modules.catalog.contracts.CatalogPublicApi
import io.modularmonolith.modules.orders.contracts.OrderLineItemContract
import io.modularmonolith.modules.orders.contracts.OrderPlacedIntegrationEvent
import io.modularmonolith.modules.orders.database.OrdersDb
import io.modularmonolith.modules.orders.domain.Customer
import io.modularmonolith.modules.orders.domain.Order
import io.modularmonolith.modules.orders.domain.OrderErrors
import io.modularmonolith.modules.orders.domain.OrderLine
import io.modularmonolith.modules.orders.domain.OrderPlacedDomainEvent
import io.modularmonolith.modules.orders.domain.ShippingAddress
import kotlinx.serialization.Serializable
import kotlin.time.Clock
import kotlin.uuid.Uuid

class PlaceOrder(private val db: OrdersDb, private val catalog: CatalogPublicApi, private val clock: Clock) {
    @Serializable
    data class Command(
        val recipientName: String = "",
        val shippingStreet: String = "",
        val shippingCity: String = "",
        val shippingCountry: String = "",
        val shippingPostalCode: String = "",
        val items: List<Line?> = emptyList(),
    )

    @Serializable
    data class Line(val productId: Uuid = Uuid.NIL, val quantity: Int = 0)

    /** Who orders. The [email] is only used when this module does not know the customer yet. */
    class Buyer(val customerId: Uuid, val email: String)

    /** Returns the id of the new order, or of the order this customer already placed with [idempotencyKey]. */
    suspend fun handle(buyer: Buyer, idempotencyKey: String?, command: Command): Result<Uuid> {
        val key = idempotencyKey?.trim()?.ifEmpty { null }
        // A null line is a line whose fields are all missing.
        val lines = command.items.map { it ?: Line() }
        validate {
            field("RecipientName", command.recipientName.trim()).maxCodePoints(200)
            field("ShippingStreet", command.shippingStreet).notBlank().maxLength(250)
            field("ShippingCity", command.shippingCity).notBlank().maxLength(100)
            field("ShippingCountry", command.shippingCountry).notBlank().maxLength(100)
            field("ShippingPostalCode", command.shippingPostalCode).notBlank().maxLength(30)
            field("IdempotencyKey", key).maxLength(100)
            field("Items", lines).notEmpty().rule("MaxLength", "must have $MAX_LINES lines or fewer.") {
                it.size <= MAX_LINES
            }
            lines.takeIf { it.size <= MAX_LINES }?.forEachIndexed { i, line ->
                field("Items[$i].ProductId", line.productId).notEmpty()
                field("Items[$i].Quantity", line.quantity).greaterThan(0).atMost(10_000)
            }
        }?.let { return it }

        if (key == null) return place(buyer, null, command, lines)
        db.orderIdByIdempotencyKey(buyer.customerId, key)?.let { return Ok(it) }
        return recoverUniqueViolation(
            OrdersDb.IDEMPOTENCY_KEY_INDEX,
            onViolation = { Ok(orderOfConcurrentRetry(buyer.customerId, key)) },
        ) {
            place(buyer, key, command, lines)
        }
    }

    private suspend fun orderOfConcurrentRetry(customerId: Uuid, key: String): Uuid =
        checkNotNull(db.orderIdByIdempotencyKey(customerId, key)) { "No order holds the idempotency key that is taken." }

    private suspend fun place(buyer: Buyer, key: String?, command: Command, lines: List<Line>): Result<Uuid> {
        val quantities = lines.groupingBy { it.productId }.fold(0) { sum, line -> sum + line.quantity }
        val products = catalog.activeProducts(quantities.keys)
        val orderLines = quantities.map { (productId, quantity) ->
            val product = products[productId] ?: return OrderErrors.productUnavailable(productId)
            OrderLine(productId, product.sku, product.name, quantity, product.unitPrice)
        }
        val currency = products.values.map { it.currency.uppercase() }.distinct().singleOrNull()
            ?: return OrderErrors.mixedCurrencies

        return db.transaction {
            val customer = findOrCreateCustomer(buyer, command.recipientName)
                ?: return@transaction OrderErrors.customerNotFound(buyer.customerId)
            val address = with(command) {
                ShippingAddress(shippingStreet, shippingCity, shippingCountry, shippingPostalCode)
            }
            val placed = Order.place(
                customer, command.recipientName, address, currency, orderLines, key, clock.now(),
            ).getOrElse { return@transaction it }
            db.insert(placed)
            Ok(placed.order.id)
        }
    }

    private suspend fun findOrCreateCustomer(buyer: Buyer, recipientName: String): Customer? {
        db.customer(buyer.customerId)?.let { return it }
        if (buyer.email.isBlank()) return null
        db.insertIfMissing(Customer.fallback(buyer.customerId, buyer.email, recipientName, clock.now()))
        // The event about this customer may have been handled in the meantime; use the row that is really there.
        return db.customer(buyer.customerId)
    }

    private companion object {
        const val MAX_LINES = 100
    }
}

class OrderPlacedHandler(private val bus: EventBus) : DomainEventHandler<OrderPlacedDomainEvent> {
    override suspend fun handle(event: OrderPlacedDomainEvent) = bus.publish(
        with(event) {
            OrderPlacedIntegrationEvent(
                id = id,
                occurredOnUtc = occurredOnUtc,
                orderId = orderId,
                orderNumber = orderNumber,
                customerId = customerId,
                customerName = customerName,
                recipientName = recipientName,
                customerEmail = customerEmail,
                shippingStreet = shippingStreet,
                shippingCity = shippingCity,
                shippingCountry = shippingCountry,
                shippingPostalCode = shippingPostalCode,
                items = items.map {
                    OrderLineItemContract(it.productId, it.sku, it.productName, it.quantity, it.unitPrice)
                },
            )
        },
    )
}

@Serializable
private class OrderPlaced(val orderId: Uuid)

fun ApiRoutes.placeOrder(useCase: PlaceOrder) = post("/api/orders", permission = "orders:create") {
    useCase.handle(PlaceOrder.Buyer(user.userId, user.email), header("Idempotency-Key"), body())
        .toReply { id -> created("/api/orders/$id", OrderPlaced(id)) }
}
