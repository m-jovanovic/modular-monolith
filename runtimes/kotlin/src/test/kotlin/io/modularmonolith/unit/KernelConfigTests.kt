package io.modularmonolith.unit

import io.modularmonolith.common.AppConfig
import io.modularmonolith.common.EventBusSettings
import io.modularmonolith.common.OutboxSettings
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class KernelConfigTests {
    private val secret = "s".repeat(64)

    private fun config(vararg variables: Pair<String, String>) =
        AppConfig(mapOf("Jwt__SecretKey" to secret) + variables)

    private fun refuses(expected: String, variables: Map<String, String>) =
        assertContains(assertFailsWith<IllegalStateException> { AppConfig(variables) }.message.orEmpty(), expected)

    @Test
    fun `has the defaults of the conformance spec`() {
        val config = config()
        assertEquals(8080, config.port)
        assertFalse(config.isDevelopment)
        assertEquals("LocalJwt", config.authenticationMode)
        assertFalse(config.isOidc)
        assertEquals("jdbc:postgresql://localhost:5432/modular_monolith", config.database.jdbcUrl)
        assertTrue(config.applyMigrationsOnStartup)
        assertFalse(config.seedDemoData)
        assertEquals("modular-monolith-api", config.jwt.issuer)
        assertEquals("modular-monolith-web", config.jwt.audience)
        assertEquals(60, config.jwt.expirationMinutes)
        assertEquals(1024, config.eventBus.channelCapacity)
        assertEquals(3, config.eventBus.maxDeliveryAttempts)
        assertEquals(75.milliseconds, config.eventBus.initialRetryDelay)
        assertNull(config.eventBus.rabbitMq)
        assertEquals(10, config.outbox.maxAttempts)
        assertEquals(30.seconds, config.outbox.retryDelay)
        assertEquals(7, config.outbox.retentionDays)
        assertEquals(20, config.authRateLimit.permits)
        assertEquals(1.minutes, config.authRateLimit.window)
        assertEquals(4, config.corsOrigins.size)
        assertNull(config.telemetry.tracesUrl)
        assertFalse(config.telemetry.isEndpointConfigured)
        assertEquals("ModularMonolith.Api", config.telemetry.serviceName)
    }

    @Test
    fun `reads the first name that holds more than whitespace`() {
        val config = config(
            "PORT" to " ", "ASPNETCORE_HTTP_PORTS" to " 9000 ", "APP_ENV" to "development",
            "Database__ApplyMigrationsOnStartup" to "false", "DATABASE_SEED_DEMO_DATA" to "1",
            "Jwt__ExpirationInMinutes" to " ", "JWT_EXPIRATION_MINUTES" to " 45 ",
            "Cors__AllowedOrigins__0" to "https://a.example",
            "Cors__AllowedOrigins__2" to "https://b.example", "EventBus__ChannelCapacity" to "1",
            "EventBus__ConsumerConcurrency" to "0", "ForwardedHeaders__TrustedProxies" to "10.0.0.0/8",
        )
        assertEquals(9000, config.port)
        assertTrue(config.isDevelopment)
        assertFalse(config.applyMigrationsOnStartup)
        assertTrue(config.seedDemoData)
        assertEquals(45, config.jwt.expirationMinutes)
        assertEquals(setOf("https://a.example", "https://b.example"), config.corsOrigins)
        assertEquals(16, config.eventBus.channelCapacity)
        assertEquals(1, config.eventBus.consumerConcurrency)
        assertEquals(1, config.outbox.dispatchConcurrency)
        assertEquals("10.0.0.0/8", config.trustedProxies)
    }

    @Test
    fun `seeds demo data only in Development with local accounts`() {
        assertFalse(config("Database__SeedDemoData" to "true").seedDemoData)
        val oidc = AppConfig(
            mapOf(
                "APP_ENV" to "Development", "Database__SeedDemoData" to "true", "AUTH_MODE" to "oidc",
                "AUTH_OIDC_AUTHORITY" to "https://id.example", "AUTH_OIDC_AUDIENCE" to "api",
                "AUTH_OIDC_AUTO_PROVISION_USERS" to "false", "FIRST_ADMIN_OIDC_SUBJECT" to "root",
            ),
        )
        assertFalse(oidc.seedDemoData)
        assertTrue(oidc.isOidc)
        assertFalse(oidc.oidc.autoProvisionUsers)
        assertTrue(oidc.oidc.requireHttpsMetadata)
        assertEquals("root", oidc.firstAdmin.oidcSubject)
    }

    @Test
    fun `reads the database as a URL, a connection string or a JDBC URL`() {
        val url = AppConfig.parseDatabase("postgres://user:pa+ss%40word@db:6000/shop?sslmode=require")
        assertEquals("jdbc:postgresql://db:6000/shop?sslmode=require", url.jdbcUrl)
        assertEquals("user", url.username)
        assertEquals("pa+ss@word", url.password)

        val bare = AppConfig.parseDatabase("postgresql://db")
        assertEquals("jdbc:postgresql://db:5432/modular_monolith", bare.jdbcUrl)
        assertNull(bare.username)

        val ado = AppConfig.parseDatabase("Host=h;Port=1;Database=d;User ID=u;PWD=p;SSL Mode=VerifyFull;Pooling=true")
        assertEquals("jdbc:postgresql://h:1/d?sslmode=verify-full", ado.jdbcUrl)
        assertEquals("u", ado.username)
        assertEquals("p", ado.password)
        assertEquals(
            "jdbc:postgresql://s:5432/modular_monolith?sslmode=require",
            AppConfig.parseDatabase("Server=s;sslmode=Require").jdbcUrl,
        )
        assertEquals("jdbc:postgresql://localhost:5432/modular_monolith", AppConfig.parseDatabase("").jdbcUrl)
        assertEquals("jdbc:postgresql://x/y", AppConfig.parseDatabase("jdbc:postgresql://x/y").jdbcUrl)
        assertEquals("jdbc:postgresql://c:5432/e", config("ConnectionStrings__Database" to "Host=c;Database=e").database.jdbcUrl)
    }

    @Test
    fun keepsServiceNamesAndCredentialsWhenParsingDatabaseUrls() {
        for (key in listOf("DATABASE_URL", "ConnectionStrings__Database")) {
            val database = config(key to "postgres://u%40x:p+%3A%40@test_db:5433/isolated?sslmode=require").database
            assertEquals("jdbc:postgresql://test_db:5433/isolated?sslmode=require", database.jdbcUrl)
            assertEquals("u@x", database.username)
            assertEquals("p+:@", database.password)
        }
        assertEquals("jdbc:postgresql://test_db:5432/app", AppConfig.parseDatabase("postgresql://test_db/app").jdbcUrl)
        assertEquals("jdbc:postgresql://[::1]:5432/app", AppConfig.parseDatabase("postgres://[::1]/app").jdbcUrl)
        assertEquals("jdbc:postgresql://[::1]:5433/app", AppConfig.parseDatabase("postgres://[::1]:5433/app").jdbcUrl)
        for (address in listOf("", "test_db:bad", "test_db:0", "test_db:65536")) {
            val bad = assertFailsWith<IllegalStateException> { AppConfig.parseDatabase("postgres://u:secret@$address/app") }
            assertFalse(bad.message.orEmpty().contains("secret"))
        }
        assertFailsWith<IllegalStateException> { AppConfig.parseDatabase("postgres:///app") }
    }

    @Test
    fun rejectsMalformedNumbersByTheSelectedSettingName() {
        for ((key, value) in listOf(
            "Outbox__MaxAttempts" to "oops",
            "Jwt__ExpirationInMinutes" to "soon",
            "JWT_EXPIRATION_MINUTES" to "1.5",
            "ASPNETCORE_HTTP_PORTS" to "2147483648",
        )) {
            refuses(key, mapOf("JWT_SECRET_KEY" to secret, key to value))
        }
        assertEquals(10, config("Outbox__MaxAttempts" to " ").outbox.maxAttempts)
        assertEquals(9000, config("PORT" to "9000", "ASPNETCORE_HTTP_PORTS" to "bad").port)
        refuses("PORT", mapOf("JWT_SECRET_KEY" to secret, "PORT" to "bad", "ASPNETCORE_HTTP_PORTS" to "9000"))
    }

    @Test
    fun readsQuotedDatabaseSettingsWithoutSplittingCredentials() {
        val database = AppConfig.parseDatabase(
            """Host=db;User Id='alice;owner';Pwd=" a;Host=other;""secret"" " ;Database=app""",
        )
        assertEquals("jdbc:postgresql://db:5432/app", database.jdbcUrl)
        assertEquals("alice;owner", database.username)
        assertEquals(" a;Host=other;\"secret\" ", database.password)
        for (bad in listOf("Pwd='secret;Host=other", "Pwd='secret'junk")) {
            val error = assertFailsWith<IllegalStateException> { AppConfig.parseDatabase(bad) }
            assertFalse(error.message.orEmpty().contains("secret"))
        }
    }

    @Test
    fun `fails fast on an unsafe token secret`() {
        refuses("must be explicitly configured", emptyMap())
        refuses("at least 64", mapOf("JWT_SECRET_KEY" to "short"))
        refuses("placeholder", mapOf("JWT_SECRET_KEY" to "replace-with-" + secret))
        assertNotNull(AppConfig(mapOf("APP_ENV" to "Development")).jwt.secretKey)
        refuses("configured together", mapOf("JWT_SECRET_KEY" to secret, "FIRST_ADMIN_EMAIL" to "a@b.co"))
        refuses("configured together", mapOf("JWT_SECRET_KEY" to secret, "FIRST_ADMIN_PASSWORD" to "x"))
        assertEquals(" x ", config("FirstAdmin__Email" to "a@b.co", "FirstAdmin__Password" to " x ").firstAdmin.password)
    }

    @Test
    fun `fails fast on an incomplete identity provider`() {
        val oidc = mapOf("Authentication__Mode" to "Oidc")
        refuses("Audience is required", oidc)
        refuses("Authority must be configured", oidc + ("AUTH_OIDC_AUDIENCE" to "api"))
        val insecure = oidc + mapOf("AUTH_OIDC_AUDIENCE" to "api", "AUTH_OIDC_AUTHORITY" to "http://id")
        refuses("https://", insecure)
        for (key in listOf("Authentication__Oidc__RequireHttpsMetadata", "AUTH_OIDC_REQUIRE_HTTPS")) {
            refuses("must be true or false", insecure + (key to "tru"))
            refuses("https://", insecure + (key to "True"))
            assertFalse(AppConfig(insecure + (key to " false ")).oidc.requireHttpsMetadata)
        }
    }

    @Test
    fun `fails fast on unusable limits and transports`() {
        for ((variable, value, expected) in listOf(
            Triple("Outbox__MaxAttempts", "0", "Outbox:MaxAttempts"),
            Triple("Outbox__RetryDelaySeconds", "-1", "Outbox:RetryDelaySeconds"),
            Triple("RateLimiting__AuthPermitLimit", "0", "RateLimiting"),
            Triple("RateLimiting__AuthWindowSeconds", "0", "RateLimiting"),
            Triple("EventBus__Transport", "kafka", "not supported"),
        )) {
            refuses(expected, mapOf("JWT_SECRET_KEY" to secret, variable to value))
        }
        assertNull(config("EventBus__Transport" to "In-Memory").eventBus.rabbitMq)
        val rabbit = assertNotNull(config("EventBus__Transport" to "RabbitMq").eventBus.rabbitMq)
        assertEquals("integration-events", rabbit.exchange)
        assertEquals("amqp://guest:guest@localhost:5672/", rabbit.connectionString)
    }

    @Test
    fun `sends telemetry over HTTP only`() {
        assertEquals("http://c:4318", config("OTEL_EXPORTER_OTLP_ENDPOINT" to "http://c:4318").telemetry.tracesUrl)
        val grpc = config("OTEL_EXPORTER_OTLP_ENDPOINT" to "http://c:4317", "OTEL_EXPORTER_OTLP_PROTOCOL" to "grpc")
        assertNull(grpc.telemetry.tracesUrl)
        assertTrue(grpc.telemetry.isEndpointConfigured)
        val both = config(
            "OTEL_EXPORTER_OTLP_HTTP_ENDPOINT" to "http://h", "OTEL_EXPORTER_OTLP_PROTOCOL" to "grpc",
            "OTEL_METRIC_EXPORT_INTERVAL" to "1", "OTEL_SERVICE_NAME" to "svc",
        )
        assertEquals("http://h", both.telemetry.tracesUrl)
        assertEquals(100.milliseconds, both.telemetry.metricInterval)
        assertEquals("svc", both.telemetry.serviceName)
    }

    @Test
    fun `keeps settings in range and outbox workers within half the pool`() {
        val bus = EventBusSettings(0, 0, Duration.ZERO, 0)
        assertEquals(1, bus.maxDeliveryAttempts)
        assertEquals(1.milliseconds, bus.initialRetryDelay)
        val outbox = OutboxSettings(workers = 8, dispatchConcurrency = 0)
        assertEquals(1, outbox.dispatchConcurrency)
        assertEquals(6, outbox.workersPerModule(poolSize = 64, modules = 5))
        assertEquals(1, outbox.workersPerModule(poolSize = 4, modules = 5))
        assertEquals(1, OutboxSettings(workers = 0).workersPerModule(64, 5))
    }
}
