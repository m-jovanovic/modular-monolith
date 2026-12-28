package io.modularmonolith.common

import java.net.URI
import java.net.URLDecoder
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class DatabaseSettings(val jdbcUrl: String, val username: String?, val password: String?)

/** [email] and [password] apply with local accounts, [oidcSubject] with an external identity provider. */
class FirstAdminSettings(val email: String, val password: String, val oidcSubject: String)

class JwtSettings(val issuer: String, val audience: String, val secretKey: String, val expirationMinutes: Int)

class OidcSettings(
    val authority: String,
    val audience: String,
    val metadataAddress: String,
    val autoProvisionUsers: Boolean,
    val requireHttpsMetadata: Boolean,
)

/** [consumerConcurrency] is how many deliveries of one subscription run at once, and the RabbitMQ prefetch. */
class EventBusSettings(
    channelCapacity: Int = 1024,
    maxDeliveryAttempts: Int = 3,
    initialRetryDelay: Duration = 75.milliseconds,
    consumerConcurrency: Int = 4,
    val rabbitMq: RabbitMqSettings? = null,
) {
    val channelCapacity = channelCapacity.coerceAtLeast(16)
    val maxDeliveryAttempts = maxDeliveryAttempts.coerceAtLeast(1)
    val initialRetryDelay = initialRetryDelay.coerceAtLeast(1.milliseconds)
    val consumerConcurrency = consumerConcurrency.coerceAtLeast(1)
}

class RabbitMqSettings(val connectionString: String, val exchange: String)

/**
 * After [maxAttempts] a message is parked with its last error. Processed rows older than [retentionDays] are purged
 * hourly; 0 or less keeps them. One worker has up to [dispatchConcurrency] messages of its batch in flight.
 */
class OutboxSettings(
    val maxAttempts: Int = 10,
    val retryDelay: Duration = 30.seconds,
    val retentionDays: Int = 7,
    workers: Int = 4,
    dispatchConcurrency: Int = 4,
) {
    val workers = workers.coerceAtLeast(1)
    val dispatchConcurrency = dispatchConcurrency.coerceAtLeast(1)

    /**
     * The workers to start for each module. A worker keeps its connection for a whole batch while the handlers it
     * waits for need connections of their own, so all of them together may hold at most half of the pool.
     */
    fun workersPerModule(poolSize: Int, modules: Int): Int = workers.coerceAtMost((poolSize / (2 * modules)).coerceAtLeast(1))
}

class RateLimitSettings(val permits: Int, val window: Duration)

/** [tracesUrl] is null when there is no OTLP/HTTP collector to send to. */
class TelemetrySettings(
    val serviceName: String,
    val tracesUrl: String?,
    val isEndpointConfigured: Boolean,
    val metricInterval: Duration,
)

/** The process configuration, read once from the environment variables every runtime shares (conformance spec 2). */
class AppConfig(variables: Map<String, String>) {
    private val env = Environment(variables)

    val port: Int = env.int("PORT", "ASPNETCORE_HTTP_PORTS", default = 8080)
    val isDevelopment: Boolean =
        env.first("ASPNETCORE_ENVIRONMENT", "APP_ENV").equals("Development", ignoreCase = true)
    val authenticationMode: String = env.first("Authentication__Mode", "AUTH_MODE") ?: "LocalJwt"
    val isOidc: Boolean = authenticationMode.equals("Oidc", ignoreCase = true)

    val database: DatabaseSettings = parseDatabase(
        env.first("DATABASE_URL", "ConnectionStrings__Database")
            ?: "postgres://modular_monolith:modular_monolith_dev_password@localhost:5432/modular_monolith",
    )
    val applyMigrationsOnStartup: Boolean =
        env.boolean("Database__ApplyMigrationsOnStartup", "DATABASE_APPLY_MIGRATIONS", default = true)

    /** The demo accounts have public passwords, so they exist only in Development and with local accounts. */
    val seedDemoData: Boolean = isDevelopment && !isOidc &&
        env.boolean("Database__SeedDemoData", "DATABASE_SEED_DEMO_DATA", default = false)

    val firstAdmin = FirstAdminSettings(
        email = env.first("FirstAdmin__Email", "FIRST_ADMIN_EMAIL").orEmpty(),
        // Not trimmed: login compares it as typed.
        password = variables["FirstAdmin__Password"].orEmpty().ifEmpty { variables["FIRST_ADMIN_PASSWORD"].orEmpty() },
        oidcSubject = env.first("FirstAdmin__OidcSubject", "FIRST_ADMIN_OIDC_SUBJECT").orEmpty(),
    )

    val oidc = OidcSettings(
        authority = env.first("Authentication__Oidc__Authority", "AUTH_OIDC_AUTHORITY").orEmpty(),
        audience = env.first("Authentication__Oidc__Audience", "AUTH_OIDC_AUDIENCE").orEmpty(),
        metadataAddress = env.first("Authentication__Oidc__MetadataAddress", "AUTH_OIDC_METADATA_ADDRESS").orEmpty(),
        autoProvisionUsers = env.boolean(
            "Authentication__Oidc__AutoProvisionUsers", "AUTH_OIDC_AUTO_PROVISION_USERS", default = true,
        ),
        requireHttpsMetadata = env.boolean(
            "Authentication__Oidc__RequireHttpsMetadata", "AUTH_OIDC_REQUIRE_HTTPS", default = true,
        ),
    )

    val jwt = JwtSettings(
        issuer = env.first("Jwt__Issuer", "JWT_ISSUER") ?: "modular-monolith-api",
        audience = env.first("Jwt__Audience", "JWT_AUDIENCE") ?: "modular-monolith-web",
        secretKey = env.first("Jwt__SecretKey", "JWT_SECRET_KEY")
            ?: if (isDevelopment) DEVELOPMENT_JWT_SECRET else "",
        expirationMinutes = env.int("Jwt__ExpirationInMinutes", "JWT_EXPIRATION_MINUTES", default = 60),
    )

    val eventBus = EventBusSettings(
        channelCapacity = env.int("EventBus__ChannelCapacity", default = 1024),
        maxDeliveryAttempts = env.int("EventBus__MaxDeliveryAttempts", default = 3),
        initialRetryDelay = env.int("EventBus__InitialRetryDelayMs", default = 75).milliseconds,
        consumerConcurrency = env.int("EventBus__ConsumerConcurrency", default = 4),
        rabbitMq = when (val transport = env.first("EventBus__Transport")?.lowercase()) {
            null, "inmemory", "in-memory" -> null
            "rabbitmq" -> RabbitMqSettings(
                env.first("EventBus__RabbitMq__ConnectionString") ?: "amqp://guest:guest@localhost:5672/",
                env.first("EventBus__RabbitMq__Exchange") ?: "integration-events",
            )
            else -> error("EventBus:Transport '$transport' is not supported; use InMemory or RabbitMq.")
        },
    )

    val outbox = OutboxSettings(
        maxAttempts = env.int("Outbox__MaxAttempts", default = 10),
        retryDelay = env.int("Outbox__RetryDelaySeconds", default = 30).seconds,
        retentionDays = env.int("Outbox__RetentionDays", default = 7),
        workers = env.int("Outbox__Workers", default = 4),
        dispatchConcurrency = eventBus.consumerConcurrency,
    )

    val authRateLimit = RateLimitSettings(
        permits = env.int("RateLimiting__AuthPermitLimit", default = 20),
        window = env.int("RateLimiting__AuthWindowSeconds", default = 60).seconds,
    )

    /** Comma-separated IP addresses and CIDR ranges. */
    val trustedProxies: String = env.first("ForwardedHeaders__TrustedProxies").orEmpty()

    val corsOrigins: Set<String> = (0..9).mapNotNull { env.first("Cors__AllowedOrigins__$it") }
        .ifEmpty { DEFAULT_CORS_ORIGINS }.toSet()

    val telemetry: TelemetrySettings = run {
        val httpEndpoint = env.first("OTEL_EXPORTER_OTLP_HTTP_ENDPOINT")
        val endpoint = env.first("OTEL_EXPORTER_OTLP_ENDPOINT")
        val isGrpc = env.first("OTEL_EXPORTER_OTLP_PROTOCOL").equals("grpc", ignoreCase = true)
        TelemetrySettings(
            serviceName = env.first("OTEL_SERVICE_NAME") ?: "ModularMonolith.Api",
            tracesUrl = httpEndpoint ?: endpoint?.takeUnless { isGrpc },
            isEndpointConfigured = (httpEndpoint ?: endpoint) != null,
            metricInterval = env.int("OTEL_METRIC_EXPORT_INTERVAL", default = 60_000).coerceAtLeast(100).milliseconds,
        )
    }

    init {
        if (isOidc) validateOidc() else validateLocalJwt()
        check(outbox.maxAttempts >= 1 && !outbox.retryDelay.isNegative()) {
            "Outbox:MaxAttempts must be positive and Outbox:RetryDelaySeconds non-negative."
        }
        check(authRateLimit.permits >= 1 && authRateLimit.window.isPositive()) {
            "RateLimiting:AuthPermitLimit and RateLimiting:AuthWindowSeconds must be positive."
        }
    }

    private fun validateLocalJwt() {
        check(jwt.secretKey.isNotBlank()) {
            "Jwt:SecretKey must be explicitly configured outside Development when Authentication:Mode is 'LocalJwt'."
        }
        check(jwt.secretKey.toByteArray().size >= MIN_JWT_SECRET_BYTES) {
            "Jwt:SecretKey must be at least 64 UTF-8 bytes long for HS512 when Authentication:Mode is 'LocalJwt'."
        }
        check(isDevelopment || PLACEHOLDER_SECRETS.none { it in jwt.secretKey.lowercase() }) {
            "Jwt:SecretKey cannot use a development or placeholder secret outside Development."
        }
        check(firstAdmin.email.isEmpty() == firstAdmin.password.isEmpty()) {
            "FirstAdmin:Email and FirstAdmin:Password must be configured together."
        }
    }

    private fun validateOidc() {
        check(oidc.audience.isNotEmpty()) { "Authentication:Oidc:Audience is required in OIDC mode." }
        check(oidc.authority.isNotEmpty()) {
            "Authentication:Oidc:Authority must be configured when Authentication:Mode is 'Oidc'."
        }
        check(!oidc.requireHttpsMetadata || oidc.authority.startsWith("https://", ignoreCase = true)) {
            "Authentication:Oidc:Authority must use https:// when RequireHttpsMetadata is enabled."
        }
    }

    /** Reads the first of several names for a setting that holds more than whitespace. */
    private class Environment(private val values: Map<String, String>) {
        fun first(vararg names: String): String? =
            names.firstNotNullOfOrNull { name -> values[name]?.trim()?.takeIf { it.isNotEmpty() } }

        fun boolean(vararg names: String, default: Boolean): Boolean =
            when (first(*names)?.lowercase()) {
                null -> default
                "true", "1", "yes", "on" -> true
                "false", "0", "no", "off" -> false
                else -> error("${names.first()} must be true or false.")
            }

        fun int(vararg names: String, default: Int): Int {
            for (name in names) {
                val value = first(name) ?: continue
                return value.toIntOrNull() ?: error("$name must be a whole number.")
            }
            return default
        }
    }

    companion object {
        private const val MIN_JWT_SECRET_BYTES = 64
        private const val DEVELOPMENT_JWT_SECRET =
            "modular-monolith-local-development-jwt-signing-key-do-not-use-in-production-64b!"
        private val PLACEHOLDER_SECRETS =
            listOf("modular-monolith-local-development-jwt-signing-key", "replace-with-", "change-in-production")
        private val DEFAULT_CORS_ORIGINS = listOf(
            "http://localhost:3000", "http://127.0.0.1:3000", "http://localhost:5173", "http://127.0.0.1:5173",
        )

        /** Accepts a `postgres://` URL, an ADO.NET connection string (`Host=...;Database=...`) or a JDBC URL. */
        fun parseDatabase(connection: String): DatabaseSettings = when {
            connection.startsWith("jdbc:postgresql://") -> DatabaseSettings(connection, null, null)
            connection.startsWith("postgres://") || connection.startsWith("postgresql://") -> parseUrl(connection)
            else -> parseKeyValues(connection)
        }

        private fun parseUrl(url: String): DatabaseSettings {
            val uri = URI(url)
            // URI loses host, port and user info for Docker service names containing underscores.
            val authority = uri.rawAuthority.orEmpty()
            val address = authority.substringAfterLast('@')
            val (host, rawPort) = Regex("""(\[[^]]+]|[\w.-]+)(?::(\d+))?""").matchEntire(address)?.destructured
                ?: error("Invalid PostgreSQL host or port.")
            val port = rawPort.ifEmpty { "5432" }.toIntOrNull()?.takeIf { it in 1..65535 }
                ?: error("Invalid PostgreSQL port.")
            // User info may hold a literal plus sign, which URLDecoder would read as a space.
            val credentials = authority.substringBeforeLast('@', "").takeIf { it.isNotEmpty() }
                ?.replace("+", "%2B")?.split(':', limit = 2)?.map { URLDecoder.decode(it, Charsets.UTF_8) }
            val database = uri.path.orEmpty().removePrefix("/").ifEmpty { "modular_monolith" }
            val query = uri.rawQuery?.let { "?$it" }.orEmpty()
            return DatabaseSettings(
                "jdbc:postgresql://$host:$port/$database$query",
                credentials?.getOrNull(0),
                credentials?.getOrNull(1),
            )
        }

        private fun parseKeyValues(connection: String): DatabaseSettings {
            val values = mutableMapOf<String, String>()
            var pos = 0
            while (pos < connection.length) {
                val start = pos
                while (pos < connection.length && connection[pos] !in "=;") pos++
                if (connection.getOrNull(pos) != '=') {
                    pos++
                    continue
                }
                val key = connection.substring(start, pos).trim().lowercase()
                pos++
                while (pos < connection.length && connection[pos].isWhitespace()) pos++
                val quote = connection.getOrNull(pos)
                if (quote == '"' || quote == '\'') {
                    // ADO.NET escapes a quote inside a quoted value by doubling it.
                    val value = StringBuilder()
                    pos++
                    while (true) {
                        val end = connection.indexOf(quote, pos)
                        check(end >= 0) { "Unterminated quoted database setting." }
                        value.append(connection, pos, end)
                        pos = end + 1
                        if (connection.getOrNull(pos) != quote) break
                        value.append(quote)
                        pos++
                    }
                    while (pos < connection.length && connection[pos].isWhitespace()) pos++
                    check(pos == connection.length || connection[pos] == ';') { "Unexpected text after quoted database setting." }
                    values[key] = value.toString()
                } else {
                    val end = connection.indexOf(';', pos).let { if (it < 0) connection.length else it }
                    values[key] = connection.substring(pos, end).trimEnd()
                    pos = end
                }
                pos++
            }
            fun value(vararg names: String) = names.firstNotNullOfOrNull(values::get)
            // Npgsql writes VerifyFull where the JDBC driver expects verify-full.
            val sslMode = value("ssl mode", "sslmode")?.lowercase()?.replace("-", "")?.let { mode ->
                if (mode.startsWith("verify")) "verify-${mode.removePrefix("verify")}" else mode
            }
            return DatabaseSettings(
                "jdbc:postgresql://${value("host", "server") ?: "localhost"}:${value("port") ?: "5432"}/" +
                    (value("database") ?: "modular_monolith") + sslMode?.let { "?sslmode=$it" }.orEmpty(),
                value("username", "user id", "userid", "uid"),
                value("password", "pwd"),
            )
        }
    }
}
