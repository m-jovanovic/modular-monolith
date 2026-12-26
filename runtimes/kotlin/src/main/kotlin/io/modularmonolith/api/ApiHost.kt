package io.modularmonolith.api

import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.netty.NettyApplicationEngine
import io.ktor.server.routing.routing
import io.modularmonolith.common.AppConfig
import io.modularmonolith.common.auth.LocalTokens
import io.modularmonolith.common.auth.OidcTokens
import io.modularmonolith.common.auth.PasswordHasher
import io.modularmonolith.common.auth.PermissionCache
import io.modularmonolith.common.auth.RequestAuthenticator
import io.modularmonolith.common.database.Database
import io.modularmonolith.common.database.SchemaMigrations
import io.modularmonolith.common.eventbus.EventBus
import io.modularmonolith.common.eventbus.EventBusDiagnostics
import io.modularmonolith.common.eventbus.InMemoryEventBus
import io.modularmonolith.common.eventbus.RabbitMqEventBus
import io.modularmonolith.common.eventbus.SubscriptionDispatcher
import io.modularmonolith.common.eventbus.Subscriptions
import io.modularmonolith.common.modules.AppModule
import io.modularmonolith.common.modules.ModuleServices
import io.modularmonolith.common.outbox.OutboxDiagnostics
import io.modularmonolith.common.telemetry.Metrics
import io.modularmonolith.common.telemetry.OtlpExporter
import io.modularmonolith.common.web.ApiRoutes
import io.modularmonolith.common.web.RateLimiter
import io.modularmonolith.common.web.TrustedProxies
import io.modularmonolith.modules.catalog.CatalogModule
import io.modularmonolith.modules.inventory.InventoryModule
import io.modularmonolith.modules.orders.OrdersModule
import io.modularmonolith.modules.shipments.ShipmentsModule
import io.modularmonolith.modules.users.UsersModule
import io.modularmonolith.modules.users.UsersSecurity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The composition root: it creates every object of the application by hand and starts and stops them in order.
 * One process has one host; an integration test can run its own, with `PORT` 0 for any free port.
 */
class ApiHost(private val config: AppConfig) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val database = Database.connect(config.database)
    private val passwords = PasswordHasher()
    private val subscriptions = Subscriptions()
    private val dispatcher = SubscriptionDispatcher(config.eventBus)
    private val eventBus: EventBus = config.eventBus.rabbitMq
        ?.let { RabbitMqEventBus(it, config.eventBus.consumerConcurrency, subscriptions, dispatcher) }
        ?: InMemoryEventBus(subscriptions, dispatcher, config.eventBus)
    private val busDiagnostics = EventBusDiagnostics(eventBus, subscriptions, dispatcher)
    private val exporter = config.telemetry.tracesUrl?.let { OtlpExporter(config.telemetry, Metrics.global, it) }

    private val services = ModuleServices(config, database, eventBus, subscriptions)
    private val localTokens = LocalTokens(config.jwt)
    private val permissionCache = PermissionCache()
    private val users = UsersModule(services, UsersSecurity(localTokens, passwords, permissionCache))
    private val catalog = CatalogModule(services)
    private val inventory = InventoryModule(services)
    private val orders = OrdersModule(services, catalog.publicApi)
    private val shipments = ShipmentsModule(services)

    /** In the order in which their schemas are migrated. */
    private val modules: List<AppModule> = listOf(users, catalog, inventory, orders, shipments)
    private val outboxes = modules.map { it.outboxProcessor }

    private val trustedProxies = TrustedProxies.parse(config.trustedProxies)
    private val authenticator = RequestAuthenticator(
        tokens = if (config.isOidc) OidcTokens(config.oidc) else localTokens,
        permissions = users,
        cache = permissionCache,
        external = if (config.isOidc) {
            RequestAuthenticator.ExternalUsers(config.oidc.autoProvisionUsers, config.firstAdmin.oidcSubject)
        } else {
            null
        },
    )
    private var server: EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration>? = null

    private val requests = RequestDrain()

    /** Requests are accepted only after everything else has started, so the first one finds a complete application. */
    suspend fun start() {
        exporter?.start(scope)
        Metrics.global.isRecording = exporter != null
        if (config.applyMigrationsOnStartup) migrate()
        eventBus.start()
        val workers = config.outbox.workersPerModule(database.poolSize, modules.size)
        if (workers < config.outbox.workers) {
            log.info("Outbox__Workers={} is limited to {} per module by the pool of {} connections.",
                config.outbox.workers, workers, database.poolSize)
        }
        outboxes.forEach { it.start(scope, workers) }
        if (config.seedDemoData) seed()
        if (!config.isOidc && config.firstAdmin.email.isNotEmpty()) {
            users.ensureFirstAdmin(config.firstAdmin.email, config.firstAdmin.password)
        }
        server = createServer().also { it.start(wait = false) }
        log.info("The Kotlin runtime listens on port {}.", port())
    }

    /** The port the server really listens on. */
    suspend fun port(): Int = checkNotNull(server) { "The host has not started." }
        .engine.resolvedConnectors().first().port

    private fun createServer() = embeddedServer(
        Netty,
        configure = {
            connector {
                host = "0.0.0.0"
                port = config.port
            }
        },
    ) {
        requests.install(this)
        traceRequests()
        allowOrigins(config.corsOrigins)
        routing {
            val routes = ApiRoutes(this, authenticator, RateLimiter(config.authRateLimit), trustedProxies)
            SystemEndpoints(config, database, modules, busDiagnostics, OutboxDiagnostics(outboxes)).map(routes)
            modules.forEach { it.mapEndpoints(routes) }
            answerUnmatched(routes)
        }
    }

    private suspend fun migrate() {
        val migrations = SchemaMigrations(database)
        for (module in modules) {
            log.info("Applying the migrations of {} (schema {}).", module.name, module.schema)
            migrations.apply(module.schema)
        }
        val leaked = database.query(
            """
            SELECT table_name FROM information_schema.tables
            WHERE table_schema = 'public' AND table_type = 'BASE TABLE' ORDER BY table_name
            """,
        ) { it.string("table_name") }
        check(leaked.isEmpty()) { "Schema isolation violation: tables found in 'public': ${leaked.joinToString()}" }
    }

    private suspend fun seed() {
        DEMO_PERSONAS.forEach { users.registerDemoUser(it.email, it.password, it.firstName, it.lastName, it.role) }
        inventory.enableDemoOpeningStock()
        catalog.seedDemoCatalog()
        // The other modules learn about the demo data through events; give those a moment before the first request.
        withTimeoutOrNull(SEED_DRAIN) { while (!isIdle()) delay(25.milliseconds) }
    }

    private suspend fun isIdle() = outboxes.all { it.isIdle() } && busDiagnostics.isIdle()

    /** Stops in the reverse order: requests first, the connection pool last. */
    suspend fun stop() {
        server?.let {
            requests.drain(REQUEST_DRAIN)
            it.stop(gracePeriodMillis = 100, timeoutMillis = 2_000)
        }
        outboxes.forEach { it.stop() }
        eventBus.stop()
        exporter?.stop()
        scope.cancel()
        passwords.close()
        database.close()
    }

    private companion object {
        val SEED_DRAIN = 5.seconds
        val REQUEST_DRAIN = 10.seconds
        val log = LoggerFactory.getLogger(ApiHost::class.java)
    }
}
