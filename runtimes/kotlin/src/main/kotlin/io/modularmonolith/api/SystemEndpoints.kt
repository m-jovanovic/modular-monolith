package io.modularmonolith.api

import io.ktor.http.HttpStatusCode
import io.modularmonolith.common.AppConfig
import io.modularmonolith.common.database.Database
import io.modularmonolith.common.eventbus.BrokerUnavailableException
import io.modularmonolith.common.eventbus.EventBusDiagnostics
import io.modularmonolith.common.eventbus.EventBusSnapshot
import io.modularmonolith.common.json.AppJson
import io.modularmonolith.common.modules.AppModule
import io.modularmonolith.common.outbox.OutboxDiagnostics
import io.modularmonolith.common.rethrowIfCancelled
import io.modularmonolith.common.web.ApiRoutes
import io.modularmonolith.common.web.HttpProblems
import io.modularmonolith.common.web.Reply
import io.modularmonolith.common.web.noContent
import io.modularmonolith.common.web.ok
import io.modularmonolith.common.web.toNoContent
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import org.slf4j.LoggerFactory
import kotlin.math.round
import kotlin.time.Duration
import kotlin.time.DurationUnit
import kotlin.time.measureTime

@Serializable
private class HealthReport(val status: String, val totalDurationMs: Double, val checks: List<HealthCheck>)

@Serializable
private class HealthCheck(val name: String, val status: String, val durationMs: Double, val error: String?)

@Serializable
private class Architecture(
    val service: String,
    val runtime: String,
    val databaseEngine: String,
    val messagingTransport: String,
    val authentication: Authentication,
    val openTelemetry: OpenTelemetry,
    val modules: List<ModuleInfo>,
    val eventBus: EventBusSnapshot,
) {
    @Serializable
    class Authentication(val mode: String, val authorizationModel: String, val oidcAuthority: String?)

    @Serializable
    class OpenTelemetry(val otlpExporterEnabled: Boolean, val signals: List<String>)

    @Serializable
    class ModuleInfo(val moduleName: String, val schemaName: String, val dbContext: String)
}

@Serializable
private class RedriveResult(val moved: Int)

/** Health, diagnostics and recovery: the endpoints that belong to the host and not to a module. */
class SystemEndpoints(
    private val config: AppConfig,
    private val database: Database,
    private val modules: List<AppModule>,
    private val eventBus: EventBusDiagnostics,
    private val outboxes: OutboxDiagnostics,
) {
    fun map(routes: ApiRoutes) = with(routes) {
        get("/health", permission = null) { ok(HealthReport(HEALTHY, 0.05, emptyList())) }
        get("/ready", permission = null) { ready() }
        get("/openapi/v1.json", permission = null) { ok(openApiDocument(routes.all)) }
        get("/api/system/architecture", permission = null) { ok(architecture()) }
        get("/api/system/demo-personas", permission = null) {
            ok(if (config.seedDemoData) DEMO_PERSONAS else emptyList())
        }

        get("/api/system/event-bus/dead-letters", permission = "system:read") { ok(eventBus.deadLetters()) }
        post("/api/system/event-bus/dead-letters/{id}/replay", permission = "system:manage") {
            eventBus.replay(uuid("id"))?.toNoContent() ?: HttpProblems.notFound
        }
        post("/api/system/event-bus/subscriptions/{name}/redrive", permission = "system:manage") {
            redrive(path("name"))
        }

        get("/api/system/outbox/failed", permission = "system:read") { ok(outboxes.failedMessages()) }
        post("/api/system/outbox/{module}/{id}/retry", permission = "system:manage") {
            if (outboxes.retry(path("module"), uuid("id"))) noContent() else HttpProblems.notFound
        }
    }

    private suspend fun ready(): Reply {
        val checks: List<HealthCheck>
        val total = measureTime { checks = modules.map { checkSchema(it.schema) } }
        val isReady = checks.all { it.status == HEALTHY }
        val report = HealthReport(if (isReady) HEALTHY else UNHEALTHY, total.roundedMillis(), checks)
        val status = if (isReady) HttpStatusCode.OK else HttpStatusCode.ServiceUnavailable
        return Reply(status, AppJson.encodeToString(report))
    }

    private suspend fun checkSchema(schema: String): HealthCheck {
        val error: String?
        val duration = measureTime {
            error = try {
                val exists = database.isTrue(
                    "SELECT EXISTS (SELECT 1 FROM information_schema.schemata WHERE schema_name = ?)", schema,
                )
                if (exists) null else "Schema missing"
            } catch (e: Exception) {
                e.rethrowIfCancelled()
                // The endpoint is anonymous, so the reason goes to the log only.
                log.warn("The readiness check of schema {} failed.", schema, e)
                "Schema check failed"
            }
        }
        return HealthCheck("schema:$schema", if (error == null) HEALTHY else UNHEALTHY, duration.roundedMillis(), error)
    }

    private suspend fun architecture() = Architecture(
        service = "Modular Monolith",
        runtime = "Kotlin ${KotlinVersion.CURRENT.major}.${KotlinVersion.CURRENT.minor} (Ktor + Coroutines)",
        databaseEngine = "PostgreSQL 18 (Schema-per-Module)",
        messagingTransport = eventBus.transportName,
        authentication = Architecture.Authentication(
            mode = config.authenticationMode,
            authorizationModel = "In-App RBAC (permissions resolved by the Users module)",
            oidcAuthority = config.oidc.authority.takeIf { config.isOidc },
        ),
        openTelemetry = Architecture.OpenTelemetry(
            config.telemetry.isEndpointConfigured, listOf("Traces", "Metrics", "Logs"),
        ),
        modules = modules.sortedBy { it.name }
            .map { Architecture.ModuleInfo(it.name, it.schema, "${it.name}DbContext") },
        eventBus = eventBus.snapshot(),
    )

    private suspend fun redrive(subscription: String): Reply = try {
        eventBus.redrive(subscription)?.let { ok(RedriveResult(it)) } ?: HttpProblems.notFound
    } catch (e: BrokerUnavailableException) {
        log.error("Redriving the dead letters of {} failed.", subscription, e)
        HttpProblems.serviceUnavailable(
            "The message broker is unavailable. Messages that were not moved are still in the dead-letter queue.",
        )
    }

    private fun Duration.roundedMillis() = round(toDouble(DurationUnit.MILLISECONDS) * 100) / 100

    private companion object {
        const val HEALTHY = "Healthy"
        const val UNHEALTHY = "Unhealthy"
        val log = LoggerFactory.getLogger(SystemEndpoints::class.java)
    }
}
