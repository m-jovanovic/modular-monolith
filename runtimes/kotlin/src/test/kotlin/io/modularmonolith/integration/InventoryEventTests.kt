package io.modularmonolith.integration

import io.modularmonolith.common.AppConfig
import io.modularmonolith.common.EventBusSettings
import io.modularmonolith.common.database.SchemaMigrations
import io.modularmonolith.common.domain.Money
import io.modularmonolith.common.domain.newId
import io.modularmonolith.common.eventbus.InMemoryEventBus
import io.modularmonolith.common.eventbus.IntegrationEvent
import io.modularmonolith.common.eventbus.SubscriptionDispatcher
import io.modularmonolith.common.eventbus.Subscriptions
import io.modularmonolith.common.inbox.Inbox
import io.modularmonolith.common.modules.ModuleServices
import io.modularmonolith.common.outbox.Outbox
import io.modularmonolith.common.outbox.WakeupSignal
import io.modularmonolith.modules.catalog.contracts.ProductDiscontinuedIntegrationEvent
import io.modularmonolith.modules.catalog.contracts.ProductPublishedIntegrationEvent
import io.modularmonolith.modules.inventory.InventoryModule
import io.modularmonolith.modules.inventory.contracts.LowStockDetectedIntegrationEvent
import io.modularmonolith.modules.inventory.contracts.OrderStockRejectedIntegrationEvent
import io.modularmonolith.modules.inventory.contracts.OrderStockReservedIntegrationEvent
import io.modularmonolith.modules.inventory.database.InventoryDb
import io.modularmonolith.modules.inventory.features.CommitDispatchedStock
import io.modularmonolith.modules.inventory.features.ReleaseOrderStock
import io.modularmonolith.modules.orders.contracts.OrderLineItemContract
import io.modularmonolith.modules.orders.contracts.OrderPlacedIntegrationEvent
import io.modularmonolith.modules.shipments.contracts.OrderCancellationAcceptedIntegrationEvent
import io.modularmonolith.modules.shipments.contracts.ShipmentDispatchedIntegrationEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Clock
import kotlin.uuid.Uuid

/** The integration events Inventory consumes, delivered through the bus and the inbox, and what it publishes back. */
@NeedsPostgres
class InventoryEventTests {
    private val test = TestDatabase()
    private val database = test.database
    private val settings = EventBusSettings(consumerConcurrency = 4)
    private val subscriptions = Subscriptions()
    private val bus = InMemoryEventBus(subscriptions, SubscriptionDispatcher(settings), settings)
    private val config = AppConfig(mapOf("DATABASE_URL" to test.url, "ASPNETCORE_ENVIRONMENT" to "Development"))
    private val module = InventoryModule(ModuleServices(config, database, bus, subscriptions))
    private val published = mutableListOf<IntegrationEvent>()

    init {
        runBlocking { SchemaMigrations(database).apply("inventory") }
        val inbox = Inbox("inventory", database, subscriptions)
        inbox.subscribe<OrderStockReservedIntegrationEvent>("test.reserved") { record(it) }
        inbox.subscribe<OrderStockRejectedIntegrationEvent>("test.rejected") { record(it) }
        inbox.subscribe<LowStockDetectedIntegrationEvent>("test.low-stock") { record(it) }
        bus.start()
    }

    private fun record(event: IntegrationEvent) {
        synchronized(published) { published.add(event) }
    }

    @AfterTest
    fun close() {
        runBlocking { bus.stop() }
        test.close()
    }

    private inline fun <reified E : IntegrationEvent> published() = published.filterIsInstance<E>()

    private suspend fun dispatchOutbox() {
        do {
            val dispatched = module.outboxProcessor.processBatch()
        } while (dispatched > 0)
    }

    private suspend fun publishProduct(sku: String = "SKU-${newId()}".take(40), id: Uuid = newId()): Uuid {
        bus.publish(
            ProductPublishedIntegrationEvent(newId(), Clock.System.now(), id, sku, "Widget", Money.of("10"), "USD"),
        )
        return id
    }

    private suspend fun stock(productId: Uuid, onHand: Int, threshold: Int = 0) {
        database.execute(
            "UPDATE inventory.stock_items SET quantity_on_hand = ?, reorder_threshold = ? WHERE product_id = ?",
            onHand, threshold, productId,
        )
    }

    private fun order(vararg lines: Pair<Uuid, Int>, orderId: Uuid = newId()) = OrderPlacedIntegrationEvent(
        newId(), Clock.System.now(), orderId, "ORD-1", newId(), "Ann Buyer", "Bo Receiver", "a@b.co", "1 Main",
        "Austin", "USA", "78701",
        lines.map { (id, quantity) -> OrderLineItemContract(id, "LINE", "Widget", quantity, Money.of("10")) },
    )

    private fun cancellation(orderId: Uuid) =
        OrderCancellationAcceptedIntegrationEvent(newId(), Clock.System.now(), orderId, "ORD-1")

    private fun dispatch(orderId: Uuid) =
        ShipmentDispatchedIntegrationEvent(newId(), Clock.System.now(), newId(), "SHP-1", orderId, "DHL", "T1")

    private data class Level(val onHand: Int, val reserved: Int, val discontinued: Boolean)

    private suspend fun level(productId: Uuid) = database.queryOne(
        """
        SELECT quantity_on_hand, quantity_reserved, is_discontinued FROM inventory.stock_items WHERE product_id = ?
        """,
        productId,
    ) { Level(it.int("quantity_on_hand"), it.int("quantity_reserved"), it.boolean("is_discontinued")) }

    private suspend fun statuses() =
        database.query("SELECT status FROM inventory.stock_reservations ORDER BY status") { it.string("status") }

    private suspend fun movements(productId: Uuid) = database.query(
        "SELECT movement_type, quantity_delta FROM inventory.stock_movements WHERE product_id = ? ORDER BY id",
        productId,
    ) { it.string("movement_type") to it.int("quantity_delta") }

    @Test
    fun missingReservedStockRollsBackReleaseAndDispatch() = runBlocking {
        val db = InventoryDb(database, Outbox("inventory", database, WakeupSignal()))
        val product = publishProduct()
        stock(product, 10)
        val placed = order(product to 2)
        bus.publish(placed)
        val before = movements(product)
        database.execute(
            """
            INSERT INTO inventory.stock_reservation_lines (id, stock_reservation_id, product_id, sku, product_name, quantity)
            SELECT gen_random_uuid(), id, gen_random_uuid(), 'MISSING', 'Missing', 1
            FROM inventory.stock_reservations WHERE order_id = ?
            """,
            placed.orderId,
        )

        assertFailsWith<NoSuchElementException> { ReleaseOrderStock(db, Clock.System).handle(placed.orderId, "ORD-1") }
        assertFailsWith<NoSuchElementException> { CommitDispatchedStock(db, Clock.System).handle(placed.orderId, "SHP-1") }

        assertEquals(listOf("Reserved"), statuses())
        assertEquals(false, database.isTrue("SELECT EXISTS (SELECT 1 FROM inventory.cancelled_orders)"))
        assertEquals(before, movements(product))
        assertEquals(Level(10, 2, false), level(product))
    }

    @Test
    fun `a published product is provisioned once, and demo products get opening stock when seeding`() = runBlocking {
        val id = publishProduct("plain")
        publishProduct("plain", id)
        assertEquals(Level(0, 0, false), level(id))
        assertEquals(emptyList(), movements(id))
        module.enableDemoOpeningStock()
        val demo = publishProduct("GPU-MOD-H200")
        assertEquals(Level(2, 0, false), level(demo))
        assertEquals(listOf("InitialStock" to 2), movements(demo))
    }

    @Test
    fun `a discontinuation is kept whichever of the two events arrives first`() = runBlocking {
        val late = publishProduct()
        bus.publish(ProductDiscontinuedIntegrationEvent(newId(), Clock.System.now(), late, "x"))
        assertEquals(true, level(late)?.discontinued)

        val early = newId()
        val event = ProductDiscontinuedIntegrationEvent(newId(), Clock.System.now(), early, "y")
        bus.publish(event)
        bus.publish(event)
        assertEquals(null, level(early))
        publishProduct(id = early)
        assertEquals(true, level(early)?.discontinued)
    }

    @Test
    fun `publish and discontinue at the same moment always end discontinued`() = runBlocking(Dispatchers.Default) {
        val ids = List(10) { newId() }
        coroutineScope {
            ids.flatMap {
                listOf(
                    async { publishProduct(id = it) },
                    async { bus.publish(ProductDiscontinuedIntegrationEvent(newId(), Clock.System.now(), it, "x")) },
                )
            }.awaitAll()
        }
        ids.forEach { assertEquals(true, level(it)?.discontinued) }
    }

    @Test
    fun `an order reserves all its lines once, commits on dispatch and ignores repeats`() = runBlocking {
        val first = publishProduct()
        val second = publishProduct()
        stock(first, 5, threshold = 3)
        stock(second, 5)
        val placed = order(first to 2, second to 1)
        bus.publish(placed)
        bus.publish(placed)
        bus.publish(placed.copy(id = newId()))
        dispatchOutbox()
        assertEquals(Level(5, 2, false), level(first))
        assertEquals(Level(5, 1, false), level(second))
        assertEquals(listOf("Reserved" to -2), movements(first))
        val reserved = published<OrderStockReservedIntegrationEvent>().single()
        assertEquals("Bo Receiver", reserved.recipientName)
        assertEquals(placed.customerId, reserved.customerId)
        assertEquals(2, reserved.reservedItems.size)
        assertEquals(3, published<LowStockDetectedIntegrationEvent>().single().availableQuantity)

        bus.publish(dispatch(placed.orderId))
        bus.publish(dispatch(placed.orderId))
        assertEquals(Level(3, 0, false), level(first))
        assertEquals(listOf("Reserved" to -2, "Dispatched" to -2), movements(first))
        assertEquals(listOf("Committed"), statuses())
    }

    @Test
    fun `an order that is short on any line reserves nothing and says why`() = runBlocking {
        val first = publishProduct()
        stock(first, 1)
        val missing = newId()
        bus.publish(order(first to 2, missing to 1))
        dispatchOutbox()
        assertEquals(Level(1, 0, false), level(first))
        assertEquals(listOf("Rejected"), statuses())
        assertEquals(emptyList(), movements(first))
        assertEquals(
            "SKU 'LINE' requested 2 but only 1 available. " +
                "SKU 'LINE' has not been provisioned in warehouse inventory.",
            published<OrderStockRejectedIntegrationEvent>().single().reason,
        )
    }

    @Test
    fun `two orders for the last unit leave exactly one reservation`() = runBlocking(Dispatchers.Default) {
        val product = publishProduct()
        val other = publishProduct()
        stock(product, 1)
        stock(other, 100)
        // Lines in opposite orders would deadlock if the rows were not locked in one order.
        coroutineScope {
            List(12) {
                async {
                    bus.publish(if (it % 2 == 0) order(product to 1, other to 1) else order(other to 1, product to 1))
                }
            }.awaitAll()
        }
        dispatchOutbox()
        assertEquals(Level(1, 1, false), level(product))
        assertEquals(Level(100, 1, false), level(other))
        assertEquals(1, published<OrderStockReservedIntegrationEvent>().size)
        assertEquals(11, published<OrderStockRejectedIntegrationEvent>().size)
    }

    @Test
    fun `a cancellation releases the reservation, or keeps a late order from reserving`() = runBlocking {
        val product = publishProduct()
        stock(product, 5)
        val placed = order(product to 2)
        bus.publish(placed)
        bus.publish(cancellation(placed.orderId))
        bus.publish(cancellation(placed.orderId))
        assertEquals(Level(5, 0, false), level(product))
        assertEquals(listOf("Reserved" to -2, "Released" to 2), movements(product))

        val early = newId()
        bus.publish(cancellation(early))
        bus.publish(order(product to 2, orderId = early))
        assertEquals(Level(5, 0, false), level(product))
        assertEquals(listOf("Released"), statuses())

        // The goods left although the reservation was released: only the stock on hand goes down.
        val other = order(product to 1)
        bus.publish(other)
        bus.publish(dispatch(placed.orderId))
        assertEquals(Level(3, 1, false), level(product))
        bus.publish(dispatch(newId()))
        assertEquals(Level(3, 1, false), level(product))
    }

    @Test
    fun `a cancellation and a dispatch at the same moment end committed`() = runBlocking(Dispatchers.Default) {
        val product = publishProduct()
        stock(product, 20)
        val orders = List(8) { order(product to 1) }
        orders.forEach { bus.publish(it) }
        coroutineScope {
            orders.flatMap {
                listOf(async { bus.publish(cancellation(it.orderId)) }, async { bus.publish(dispatch(it.orderId)) })
            }.awaitAll()
        }
        assertEquals(Level(12, 0, false), level(product))
        assertEquals(List(8) { "Committed" }, statuses())
    }
}
