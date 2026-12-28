package io.modularmonolith.common;

import io.modularmonolith.common.eventbus.EventBusOptions;
import io.modularmonolith.common.eventbus.RabbitMqOptions;
import io.modularmonolith.common.outbox.OutboxOptions;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public final class AppEnvironmentConfig {
    public record DatabaseConnectionSpec(String jdbcUrl, String username, String password) {
    }

    public static final int MIN_JWT_SECRET_BYTES = 64;
    public static final String DEV_JWT_SECRET_FALLBACK =
            "modular-monolith-local-development-jwt-signing-key-do-not-use-in-production-64b!";

    private final DatabaseConnectionSpec database;
    private final boolean applyMigrationsOnStartup;
    private final boolean seedDemoData;
    private final String firstAdminEmail;
    private final String firstAdminPassword;
    private final String firstAdminOidcSubject;
    private final String environment;
    private final String authMode;
    private final String oidcAuthority;
    private final String oidcAudience;
    private final String oidcMetadataAddress;
    private final boolean oidcAutoProvisionUsers;
    private final boolean oidcRequireHttpsMetadata;
    private final String jwtIssuer;
    private final String jwtAudience;
    private final String jwtSecretKey;
    private final int jwtExpirationMinutes;
    private final EventBusOptions eventBusOptions;
    private final String eventBusTransport;
    private final RabbitMqOptions rabbitMqOptions;
    private final OutboxOptions outboxOptions;
    private final int authRateLimitPermits;
    private final int authRateLimitWindowSeconds;
    private final TrustedProxies trustedProxies;
    private final List<String> corsAllowedOrigins;
    private final String otelServiceName;
    private final String otlpHttpEndpoint;
    private final String otlpReportedEndpoint;
    private final long otelMetricExportIntervalMillis;

    public AppEnvironmentConfig(Map<String, String> env) {
        String dbUrl = firstNonBlank(env, "APP_TEST_DATABASE_URL", "DATABASE_URL", "SPRING_DATASOURCE_URL");
        String adoConn = firstNonBlank(env, "ConnectionStrings__Database", "ConnectionStrings:Database");
        DatabaseConnectionSpec parsedDb = parseDatabaseConnection(dbUrl, adoConn);
        String fallbackUser = firstNonBlank(env, "SPRING_DATASOURCE_USERNAME");
        String fallbackPass = firstNonBlank(env, "SPRING_DATASOURCE_PASSWORD");
        this.database = new DatabaseConnectionSpec(
                parsedDb.jdbcUrl(),
                parsedDb.username() != null ? parsedDb.username() : fallbackUser,
                parsedDb.password() != null ? parsedDb.password() : fallbackPass);

        this.applyMigrationsOnStartup = parseBool(
                env, true, "Database__ApplyMigrationsOnStartup", "DATABASE_APPLY_MIGRATIONS");
        this.environment = firstNonBlankOrDefault(
                env, "Production", "ASPNETCORE_ENVIRONMENT", "APP_ENV");
        this.authMode = firstNonBlankOrDefault(env, "LocalJwt", "Authentication__Mode", "AUTH_MODE");
        if (!isOidcMode() && !"LocalJwt".equalsIgnoreCase(authMode)) {
            throw new IllegalStateException("Authentication:Mode must be LocalJwt or Oidc, not '" + authMode + "'.");
        }
        boolean seedRequested = parseBool(env, false, "Database__SeedDemoData", "DATABASE_SEED_DEMO_DATA");
        this.seedDemoData = seedRequested && isDevelopment() && !isOidcMode();
        this.firstAdminEmail = firstNonBlankOrDefault(env, "", "FirstAdmin__Email", "FIRST_ADMIN_EMAIL");
        String adminPassword = env.getOrDefault("FirstAdmin__Password", ""); // not trimmed: login compares it as typed
        this.firstAdminPassword = adminPassword.isEmpty()
                ? env.getOrDefault("FIRST_ADMIN_PASSWORD", "")
                : adminPassword;
        this.firstAdminOidcSubject = firstNonBlankOrDefault(
                env, "", "FirstAdmin__OidcSubject", "FIRST_ADMIN_OIDC_SUBJECT");
        this.oidcAuthority = firstNonBlankOrDefault(env, "", "Authentication__Oidc__Authority", "AUTH_OIDC_AUTHORITY");
        this.oidcAudience = firstNonBlankOrDefault(env, "", "Authentication__Oidc__Audience", "AUTH_OIDC_AUDIENCE");
        this.oidcMetadataAddress = firstNonBlankOrDefault(
                env, "", "Authentication__Oidc__MetadataAddress", "AUTH_OIDC_METADATA_ADDRESS");
        this.oidcAutoProvisionUsers = parseBool(
                env, true, "Authentication__Oidc__AutoProvisionUsers", "AUTH_OIDC_AUTO_PROVISION_USERS");
        this.oidcRequireHttpsMetadata = parseBool(
                env, true, "Authentication__Oidc__RequireHttpsMetadata", "AUTH_OIDC_REQUIRE_HTTPS");

        this.jwtIssuer = firstNonBlankOrDefault(env, "modular-monolith-api", "Jwt__Issuer", "JWT_ISSUER");
        this.jwtAudience = firstNonBlankOrDefault(env, "modular-monolith-web", "Jwt__Audience", "JWT_AUDIENCE");
        String configuredSecret = firstNonBlank(env, "Jwt__SecretKey", "JWT_SECRET_KEY");
        if (configuredSecret != null) {
            this.jwtSecretKey = configuredSecret;
        } else if (isDevelopment()) {
            this.jwtSecretKey = DEV_JWT_SECRET_FALLBACK;
        } else {
            this.jwtSecretKey = "";
        }
        this.jwtExpirationMinutes = parseInt(env, 60, "Jwt__ExpirationInMinutes", "JWT_EXPIRATION_MINUTES");

        if (!isOidcMode()) {
            if (jwtSecretKey.isBlank()) {
                throw new IllegalStateException(
                        "Jwt:SecretKey must be explicitly configured outside Development when Authentication:Mode is 'LocalJwt'.");
            }
            if (jwtSecretKey.getBytes(StandardCharsets.UTF_8).length < MIN_JWT_SECRET_BYTES) {
                throw new IllegalStateException(
                        "Jwt:SecretKey must be at least 64 UTF-8 bytes long for HS512 when Authentication:Mode is 'LocalJwt'.");
            }
            if (!isDevelopment() && isPlaceholderSecret(jwtSecretKey)) {
                throw new IllegalStateException(
                        "Jwt:SecretKey cannot use a development or placeholder secret outside Development.");
            }
            if (firstAdminEmail.isEmpty() != firstAdminPassword.isEmpty()) {
                throw new IllegalStateException(
                        "FirstAdmin:Email and FirstAdmin:Password must be configured together.");
            }
        }
        if (isOidcMode()) {
            if (oidcAudience.isBlank()) {
                throw new IllegalStateException("Authentication:Oidc:Audience is required in OIDC mode.");
            }
            if (oidcAuthority.isBlank()) {
                throw new IllegalStateException(
                        "Authentication:Oidc:Authority must be configured when Authentication:Mode is 'Oidc'.");
            }
            if (oidcRequireHttpsMetadata && !oidcAuthority.toLowerCase(Locale.ROOT).startsWith("https://")) {
                throw new IllegalStateException(
                        "Authentication:Oidc:Authority must use https:// when RequireHttpsMetadata is enabled.");
            }
        }

        int capacity = parseInt(env, 1024, "EventBus__ChannelCapacity", "EVENTBUS_CHANNEL_CAPACITY");
        int maxAttempts = parseInt(env, 3, "EventBus__MaxDeliveryAttempts", "EVENTBUS_MAX_DELIVERY_ATTEMPTS");
        int retryDelayMs = parseInt(env, 75, "EventBus__InitialRetryDelayMs", "EVENTBUS_INITIAL_RETRY_DELAY_MS");
        this.eventBusOptions = new EventBusOptions(capacity, maxAttempts, retryDelayMs,
                parseInt(env, EventBusOptions.DEFAULT_CONSUMER_CONCURRENCY, "EventBus__ConsumerConcurrency"));
        String transport = firstNonBlank(env, "EventBus__Transport");
        if (transport == null || transport.equalsIgnoreCase("InMemory") || transport.equalsIgnoreCase("in-memory")) {
            this.eventBusTransport = "InMemory";
        } else if (transport.equalsIgnoreCase("RabbitMq")) {
            this.eventBusTransport = "RabbitMq";
        } else {
            throw new IllegalStateException(
                    "EventBus:Transport '" + transport + "' is not supported; use InMemory or RabbitMq.");
        }
        this.rabbitMqOptions = new RabbitMqOptions(
                firstNonBlank(env, "EventBus__RabbitMq__ConnectionString"),
                firstNonBlank(env, "EventBus__RabbitMq__Exchange"),
                eventBusOptions.consumerConcurrency());
        int outboxAttempts = parseInt(env, 10, "Outbox__MaxAttempts");
        int outboxDelay = parseInt(env, 30, "Outbox__RetryDelaySeconds");
        if (outboxAttempts < 1 || outboxDelay < 0) {
            throw new IllegalStateException(
                    "Outbox:MaxAttempts must be positive and Outbox:RetryDelaySeconds non-negative.");
        }
        this.outboxOptions = new OutboxOptions(
                outboxAttempts, outboxDelay, parseInt(env, 7, "Outbox__RetentionDays"),
                parseInt(env, OutboxOptions.DEFAULT_WORKERS, "Outbox__Workers"),
                eventBusOptions.consumerConcurrency());
        this.authRateLimitPermits = parseInt(env, 20, "RateLimiting__AuthPermitLimit");
        this.authRateLimitWindowSeconds = parseInt(env, 60, "RateLimiting__AuthWindowSeconds");
        this.trustedProxies = TrustedProxies.parse(firstNonBlank(env, "ForwardedHeaders__TrustedProxies"));
        if (authRateLimitPermits < 1 || authRateLimitWindowSeconds < 1) {
            throw new IllegalStateException(
                    "RateLimiting:AuthPermitLimit and RateLimiting:AuthWindowSeconds must be positive.");
        }

        List<String> origins = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            String origin = firstNonBlank(env, "Cors__AllowedOrigins__" + i);
            if (origin != null) {
                origins.add(origin);
            }
        }
        if (origins.isEmpty()) {
            origins.add("http://localhost:3000");
            origins.add("http://127.0.0.1:3000");
            origins.add("http://localhost:5173");
            origins.add("http://127.0.0.1:5173");
        }
        this.corsAllowedOrigins = List.copyOf(origins);

        this.otelServiceName = firstNonBlankOrDefault(env, "ModularMonolith.Api", "OTEL_SERVICE_NAME");
        String httpEndpoint = firstNonBlank(env, "OTEL_EXPORTER_OTLP_HTTP_ENDPOINT");
        String genericEndpoint = firstNonBlank(env, "OTEL_EXPORTER_OTLP_ENDPOINT");
        String protocol = firstNonBlankOrDefault(env, "", "OTEL_EXPORTER_OTLP_PROTOCOL");

        this.otlpReportedEndpoint = httpEndpoint != null ? httpEndpoint : genericEndpoint;
        this.otlpHttpEndpoint = httpEndpoint == null && "grpc".equalsIgnoreCase(protocol) ? null : otlpReportedEndpoint;
        this.otelMetricExportIntervalMillis = Math.max(100, parseInt(env, 60_000, "OTEL_METRIC_EXPORT_INTERVAL"));
    }

    public static AppEnvironmentConfig fromSystemEnv() {
        return new AppEnvironmentConfig(System.getenv());
    }

    public static DatabaseConnectionSpec parseDatabaseConnection(
            String databaseUrl,
            String connectionStringDatabase) {
        String raw = (databaseUrl != null && !databaseUrl.isBlank()) ? databaseUrl.trim()
                : (connectionStringDatabase != null && !connectionStringDatabase.isBlank()) ? connectionStringDatabase.trim()
                : "postgres://modular_monolith:modular_monolith_dev_password@localhost:5432/modular_monolith";

        if (raw.startsWith("jdbc:postgresql://")) {
            return new DatabaseConnectionSpec(raw, null, null);
        }

        if (raw.startsWith("postgres://") || raw.startsWith("postgresql://")) {
            String httpNormalized = raw.startsWith("postgres://")
                    ? "http://" + raw.substring("postgres://".length())
                    : "http://" + raw.substring("postgresql://".length());
            URI uri = URI.create(httpNormalized);
            // Split by hand: URI finds no host, port or user in an authority like u:p@my_db:5432.
            String authority = uri.getRawAuthority() != null ? uri.getRawAuthority() : "";
            int at = authority.lastIndexOf('@');
            String address = at + 1 < authority.length() ? authority.substring(at + 1) : "localhost";
            if (!address.matches(".*:\\d+")) {
                address += ":5432";
            }
            String path = uri.getPath() != null && uri.getPath().length() > 1 ? uri.getPath().substring(1) : "modular_monolith";
            String query = uri.getRawQuery();

            String username = null;
            String password = null;
            String userInfo = at > 0 ? authority.substring(0, at) : "";
            if (!userInfo.isEmpty()) {
                // URI user info permits literal plus signs. URLDecoder treats them as form spaces.
                userInfo = userInfo.replace("+", "%2B");
                int colon = userInfo.indexOf(':');
                if (colon >= 0) {
                    username = URLDecoder.decode(userInfo.substring(0, colon), StandardCharsets.UTF_8);
                    password = URLDecoder.decode(userInfo.substring(colon + 1), StandardCharsets.UTF_8);
                } else {
                    username = URLDecoder.decode(userInfo, StandardCharsets.UTF_8);
                }
            }

            String jdbc = "jdbc:postgresql://" + address + "/" + path
                    + (query != null && !query.isBlank() ? "?" + query : "");
            return new DatabaseConnectionSpec(jdbc, username, password);
        }

        Map<String, String> kv = databaseSettings(raw);
        String host = kv.getOrDefault("host", kv.getOrDefault("server", "localhost"));
        String port = kv.getOrDefault("port", "5432");
        String db = kv.getOrDefault("database", "modular_monolith");
        String user = kv.getOrDefault("username", kv.getOrDefault("user id", kv.getOrDefault("userid", kv.get("uid"))));
        String pass = kv.getOrDefault("password", kv.get("pwd"));
        String sslMode = kv.getOrDefault("ssl mode", kv.get("sslmode"));
        String jdbc = "jdbc:postgresql://" + host + ":" + port + "/" + db
                + (sslMode != null && !sslMode.isBlank() ? "?sslmode=" + pgjdbcSslMode(sslMode) : "");
        return new DatabaseConnectionSpec(jdbc, user, pass);
    }

    private static Map<String, String> databaseSettings(String raw) {
        Map<String, String> settings = new HashMap<>();
        int pos = 0;
        while (pos < raw.length()) {
            int start = pos;
            while (pos < raw.length() && raw.charAt(pos) != '=' && raw.charAt(pos) != ';') {
                pos++;
            }
            if (pos == raw.length() || raw.charAt(pos) != '=') {
                pos++;
                continue;
            }
            String key = raw.substring(start, pos).trim().toLowerCase(Locale.ROOT);
            pos++;
            while (pos < raw.length() && Character.isWhitespace(raw.charAt(pos))) {
                pos++;
            }
            char quote = pos < raw.length() ? raw.charAt(pos) : 0;
            if (quote == '"' || quote == '\'') {
                // ADO.NET escapes a quote inside a quoted value by doubling it.
                StringBuilder value = new StringBuilder();
                pos++;
                while (true) {
                    int end = raw.indexOf(quote, pos);
                    if (end < 0) {
                        throw new IllegalStateException("Unterminated quoted database setting.");
                    }
                    value.append(raw, pos, end);
                    pos = end + 1;
                    if (pos == raw.length() || raw.charAt(pos) != quote) {
                        break;
                    }
                    value.append(quote);
                    pos++;
                }
                while (pos < raw.length() && Character.isWhitespace(raw.charAt(pos))) {
                    pos++;
                }
                if (pos < raw.length() && raw.charAt(pos) != ';') {
                    throw new IllegalStateException("Unexpected text after quoted database setting.");
                }
                settings.put(key, value.toString());
            } else {
                int valueStart = pos;
                int end = raw.indexOf(';', pos);
                pos = end == -1 ? raw.length() : end;
                settings.put(key, raw.substring(valueStart, pos).stripTrailing());
            }
            pos++;
        }
        return settings;
    }

    /** Npgsql's {@code SSL Mode} values ({@code VerifyFull}) in pgjdbc's spelling ({@code verify-full}). */
    private static String pgjdbcSslMode(String npgsqlMode) {
        String mode = npgsqlMode.trim().toLowerCase(Locale.ROOT).replace("-", "");
        return switch (mode) {
            case "verifyca" -> "verify-ca";
            case "verifyfull" -> "verify-full";
            case "disable", "allow", "prefer", "require" -> mode;
            default -> throw new IllegalStateException("SSL Mode '" + npgsqlMode
                    + "' in ConnectionStrings:Database is not supported; use Disable, Allow, Prefer, Require, VerifyCA"
                    + " or VerifyFull.");
        };
    }

    private static String firstNonBlank(Map<String, String> env, String... keys) {
        for (String key : keys) {
            String v = env.get(key);
            if (v != null && !v.isBlank()) {
                return v.trim();
            }
        }
        return null;
    }

    private static String firstNonBlankOrDefault(Map<String, String> env, String fallback, String... keys) {
        String found = firstNonBlank(env, keys);
        return found != null ? found : fallback;
    }

    private static boolean parseBool(Map<String, String> env, boolean fallback, String... keys) {
        String value = firstNonBlank(env, keys);
        if (value == null) {
            return fallback;
        }
        return switch (value.toLowerCase(Locale.ROOT)) {
            case "true", "1", "yes", "on" -> true;
            case "false", "0", "no", "off" -> false;
            default -> throw new IllegalStateException(keys[0] + " must be true or false, not '" + value + "'.");
        };
    }

    private static int parseInt(Map<String, String> env, int fallback, String... keys) {
        String value = firstNonBlank(env, keys);
        if (value == null) {
            return fallback;
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException ex) {
            throw new IllegalStateException(keys[0] + " must be a whole number, not '" + value + "'.", ex);
        }
    }

    private static boolean isPlaceholderSecret(String value) {
        String lower = value.toLowerCase(Locale.ROOT);
        return lower.contains("modular-monolith-local-development-jwt-signing-key")
                || lower.contains("replace-with-")
                || lower.contains("change-in-production");
    }

    public boolean isDevelopment() {
        return "Development".equalsIgnoreCase(environment);
    }

    public boolean oidcRequireHttpsMetadata() {
        return oidcRequireHttpsMetadata;
    }

    public DatabaseConnectionSpec database() {
        return database;
    }

    public boolean applyMigrationsOnStartup() {
        return applyMigrationsOnStartup;
    }

    public boolean seedDemoData() {
        return seedDemoData;
    }

    /** The first administrator's email in LocalJwt mode, or empty. */
    public String firstAdminEmail() {
        return firstAdminEmail;
    }

    public String firstAdminPassword() {
        return firstAdminPassword;
    }

    /** The token subject of the first administrator in Oidc mode, or empty. */
    public String firstAdminOidcSubject() {
        return firstAdminOidcSubject;
    }

    public String authMode() {
        return authMode;
    }

    public boolean isOidcMode() {
        return "Oidc".equalsIgnoreCase(authMode);
    }

    public String oidcAuthority() {
        return oidcAuthority;
    }

    public String oidcAudience() {
        return oidcAudience;
    }

    public String oidcMetadataAddress() {
        return oidcMetadataAddress;
    }

    public boolean oidcAutoProvisionUsers() {
        return oidcAutoProvisionUsers;
    }

    public String jwtIssuer() {
        return jwtIssuer;
    }

    public String jwtAudience() {
        return jwtAudience;
    }

    public String jwtSecretKey() {
        return jwtSecretKey;
    }

    public int jwtExpirationMinutes() {
        return jwtExpirationMinutes;
    }

    public EventBusOptions eventBusOptions() {
        return eventBusOptions;
    }

    /** {@code InMemory} or {@code RabbitMq}. */
    public String eventBusTransport() {
        return eventBusTransport;
    }

    public RabbitMqOptions rabbitMqOptions() {
        return rabbitMqOptions;
    }

    /** As configured; the workers actually started are the {@code OutboxOptions} bean, after the pool guard. */
    public OutboxOptions outboxOptions() {
        return outboxOptions;
    }

    public int authRateLimitPermits() {
        return authRateLimitPermits;
    }

    public int authRateLimitWindowSeconds() {
        return authRateLimitWindowSeconds;
    }

    public TrustedProxies trustedProxies() {
        return trustedProxies;
    }

    public List<String> corsAllowedOrigins() {
        return corsAllowedOrigins;
    }

    public String otelServiceName() {
        return otelServiceName;
    }

    /** OTEL_METRIC_EXPORT_INTERVAL in milliseconds (default 60000). */
    public long otelMetricExportIntervalMillis() {
        return otelMetricExportIntervalMillis;
    }

    public String otlpHttpEndpoint() {
        return otlpHttpEndpoint;
    }

    public String otlpReportedEndpoint() {
        return otlpReportedEndpoint;
    }
}
