package io.modularmonolith.integration

import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.routing.routing
import io.modularmonolith.common.AppConfig
import io.modularmonolith.common.RateLimitSettings
import io.modularmonolith.common.auth.ExternalIdentity
import io.modularmonolith.common.auth.PermissionCache
import io.modularmonolith.common.auth.PermissionService
import io.modularmonolith.common.auth.RequestAuthenticator
import io.modularmonolith.common.auth.TokenClaims
import io.modularmonolith.common.auth.UserPermissions
import io.modularmonolith.common.database.SchemaMigrations
import io.modularmonolith.common.domain.Money
import io.modularmonolith.common.domain.newId
import io.modularmonolith.common.eventbus.InMemoryEventBus
import io.modularmonolith.common.eventbus.IntegrationEvent
import io.modularmonolith.common.eventbus.IntegrationEventHandler
import io.modularmonolith.common.eventbus.SubscriptionDispatcher
import io.modularmonolith.common.eventbus.Subscriptions
import io.modularmonolith.common.inbox.Inbox
import io.modularmonolith.common.modules.ModuleServices
import io.modularmonolith.common.web.ApiRoutes
import io.modularmonolith.common.web.RateLimiter
import io.modularmonolith.common.web.TrustedProxies
import io.modularmonolith.modules.catalog.contracts.CatalogPublicApi
import io.modularmonolith.modules.catalog.contracts.ProductSnapshot
import io.modularmonolith.modules.inventory.contracts.OrderStockRejectedIntegrationEvent
import io.modularmonolith.modules.inventory.contracts.OrderStockReservedIntegrationEvent
import io.modularmonolith.modules.inventory.contracts.ReservedOrderLineContract
import io.modularmonolith.modules.orders.OrdersModule
import io.modularmonolith.modules.orders.contracts.OrderPlacedIntegrationEvent
import io.modularmonolith.modules.shipments.ShipmentsModule
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpHeaders
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.uuid.Uuid

/**
 * The Orders and Shipments modules with the real database, bus, outbox and HTTP routes. The test plays the other
 * modules: it sets the products on sale, publishes Inventory's answers and makes up the users. No worker runs in the
 * background; [settle] delivers the outbox messages, so a test decides when an event arrives.
 */
class OrderingHost : AutoCloseable {
    class Caller(val userId: Uuid, vararg val permissions: String)

    class Response(val status: Int, val headers: HttpHeaders, private val body: String) {
        val json: JsonObject by lazy { Json.parseToJsonElement(body).jsonObject }
        val title: String? get() = json.text("title")
        val errorCodes: List<String?> get() = json.getValue("errors").jsonArray.map { it.jsonObject.text("code") }
        val items: List<JsonObject> get() = json.getValue("items").jsonArray.map { it.jsonObject }
    }

    val buyer = customer()
    val staff = Caller(newId(), "orders:read", "orders:create", "orders:manage", "shipments:read", "shipments:manage")
    val products = mutableMapOf<Uuid, ProductSnapshot>()

    /** Runs whenever Orders asks for products, which is between its idempotency check and its insert. */
    var onCatalogCall: suspend () -> Unit = {}
    val published = CopyOnWriteArrayList<IntegrationEvent>()

    private val test = TestDatabase()
    val database = test.database
    private val config = AppConfig(mapOf("DATABASE_URL" to test.url, "ASPNETCORE_ENVIRONMENT" to "Development"))
    private val subscriptions = Subscriptions()
    private val bus = InMemoryEventBus(subscriptions, SubscriptionDispatcher(config.eventBus), config.eventBus)
    private val catalog = object : CatalogPublicApi {
        override suspend fun activeProducts(productIds: Collection<Uuid>): Map<Uuid, ProductSnapshot> {
            onCatalogCall()
            return products.filterKeys { it in productIds }
        }
    }
    private val services = ModuleServices(config, database, bus, subscriptions)
    val orders = OrdersModule(services, catalog)
    val shipments = ShipmentsModule(services)
    private val http = HttpClient.newHttpClient()

    private object FakeUsers : PermissionService {
        override suspend fun permissionsOf(identityId: String): UserPermissions {
            val (userId, permissions) = identityId.split('|')
            return UserPermissions(Uuid.parse(userId), permissions.split(',').toSet())
        }

        override suspend fun adminExists() = true

        override suspend fun provisionExternalUser(identity: ExternalIdentity): UserPermissions? = null
    }

    private val server = embeddedServer(Netty, port = 0, host = "127.0.0.1") {
        val authenticator = RequestAuthenticator({ token ->
            val (identity, email) = token.split(';')
            TokenClaims(subject = identity, identityId = identity, email = email)
        }, FakeUsers, PermissionCache())
        routing {
            val limiter = RateLimiter(RateLimitSettings(1, Duration.INFINITE))
            val routes = ApiRoutes(this, authenticator, limiter, TrustedProxies.parse(""))
            orders.mapEndpoints(routes)
            shipments.mapEndpoints(routes)
        }
    }
    private val port: Int

    init {
        val recorder = Inbox("orders", database, subscriptions)
        recorder.subscribe("test.order-placed", IntegrationEventHandler<OrderPlacedIntegrationEvent> { published += it })
        port = runBlocking {
            SchemaMigrations(database).run {
                apply("orders")
                apply("shipments")
            }
            bus.start()
            server.start(wait = false)
            server.engine.resolvedConnectors().first().port
        }
    }

    override fun close() {
        http.close()
        server.stop(0, 1_000)
        runBlocking { bus.stop() }
        test.close()
    }

    fun customer() = Caller(newId(), "orders:read", "orders:create", "shipments:read")

    fun product(price: String, currency: String = "USD", sku: String = "SKU-${products.size}"): Uuid =
        newId().also { products[it] = ProductSnapshot(it, sku, "Product $sku", Money.of(price), currency, 100) }

    suspend fun publish(event: IntegrationEvent) = bus.publish(event)

    /** Delivers everything the two modules raised, and what that raises in turn. */
    suspend fun settle() {
        do {
            val dispatched = orders.outboxProcessor.processBatch() + shipments.outboxProcessor.processBatch()
        } while (dispatched > 0)
        assertEquals(emptyList(), orders.outboxProcessor.failedMessages(10) + shipments.outboxProcessor.failedMessages(10))
    }

    suspend fun send(
        method: String, path: String, caller: Caller?, body: String? = null, vararg headers: Pair<String, String>,
        email: String = "buyer@example.com",
    ): Response = withContext(Dispatchers.IO) {
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path"))
            .method(method, body?.let(HttpRequest.BodyPublishers::ofString) ?: HttpRequest.BodyPublishers.noBody())
        if (body != null) request.header("Content-Type", "application/json")
        if (caller != null) {
            request.header("Authorization", "Bearer ${caller.userId}|${caller.permissions.joinToString(",")};$email")
        }
        headers.forEach { (name, value) -> request.header(name, value) }
        val response = http.send(request.build(), HttpResponse.BodyHandlers.ofString())
        Response(response.statusCode(), response.headers(), response.body())
    }

    suspend fun get(path: String, caller: Caller) = send("GET", path, caller).also { assertEquals(200, it.status) }.json

    fun orderBody(vararg lines: Pair<Uuid, Int>, recipientName: String = "Loading Dock"): String {
        val items = lines.joinToString(",") { (id, quantity) -> """{"productId":"$id","quantity":$quantity}""" }
        return """{"recipientName":"$recipientName","shippingStreet":"1 Main St","shippingCity":"Austin",""" +
            """"shippingCountry":"USA","shippingPostalCode":"78701","items":[$items]}"""
    }

    suspend fun placeOrder(product: Uuid, quantity: Int = 1, caller: Caller = buyer): Uuid {
        val response = send("POST", "/api/orders", caller, orderBody(product to quantity))
        assertEquals(201, response.status)
        return Uuid.parse(checkNotNull(response.json.text("orderId")))
    }

    fun placedEvent(orderId: Uuid): OrderPlacedIntegrationEvent =
        published.filterIsInstance<OrderPlacedIntegrationEvent>().single { it.orderId == orderId }

    fun stockReserved(placed: OrderPlacedIntegrationEvent) = OrderStockReservedIntegrationEvent(
        newId(), Clock.System.now(), placed.orderId, placed.customerId, placed.orderNumber, placed.recipientName,
        placed.shippingStreet, placed.shippingCity, placed.shippingCountry, placed.shippingPostalCode,
        placed.items.map { ReservedOrderLineContract(it.productId, it.sku, it.productName, it.quantity) },
    )

    fun stockRejected(placed: OrderPlacedIntegrationEvent, reason: String) =
        OrderStockRejectedIntegrationEvent(newId(), Clock.System.now(), placed.orderId, placed.orderNumber, reason)

    /** Places an order that Inventory can fulfil and returns it with its pending shipment. */
    suspend fun confirmedOrder(caller: Caller = buyer): Pair<Uuid, Uuid> {
        val orderId = placeOrder(product("10.00"), caller = caller)
        settle()
        publish(stockReserved(placedEvent(orderId)))
        return orderId to checkNotNull(shipmentOf(orderId))
    }

    suspend fun shipmentOf(orderId: Uuid): Uuid? =
        database.queryOne("SELECT id FROM shipments.shipments WHERE order_id = ?", orderId) { it.uuid("id") }

    suspend fun order(id: Uuid): JsonObject = get("/api/orders/$id", staff)

    suspend fun shipment(id: Uuid): JsonObject = get("/api/shipments/$id", staff)

    suspend fun count(sql: String, vararg args: Any?): Int =
        checkNotNull(database.queryOne("SELECT ($sql)::int AS n", *args) { it.int("n") })
}

fun JsonObject.text(name: String): String? = (getValue(name) as JsonPrimitive).contentOrNull

fun JsonElement.texts(name: String): List<String?> = jsonArray.map { it.jsonObject.text(name) }
