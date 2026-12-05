package io.modularmonolith.api;

import io.modularmonolith.common.application.IEventBusDiagnostics;
import io.modularmonolith.common.application.IRequestAuthenticator;
import io.modularmonolith.common.infrastructure.AppEnvironmentConfig;
import io.modularmonolith.common.infrastructure.RegisteredModuleSchema;
import io.modularmonolith.common.presentation.AppFunctionalRoutes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.web.servlet.function.RouterFunctions;
import org.springframework.web.servlet.function.ServerResponse;

@Configuration
public class SystemHttpRouter {
    private static final List<String> REQUIRED_SCHEMAS =
            List.of("users", "catalog", "inventory", "orders", "shipments");
    private static final List<String> OTEL_SIGNALS = List.of("Traces", "Metrics", "Logs");

    public record HealthCheckEntry(String name, String status, double durationMs, String error) {
    }

    public record HealthReportDto(String status, double totalDurationMs, List<HealthCheckEntry> checks) {
    }

    @Bean
    public RouterFunction<ServerResponse> systemEndpoints(
            AppEnvironmentConfig config,
            JdbcTemplate jdbcTemplate,
            List<RegisteredModuleSchema> registeredSchemas,
            IEventBusDiagnostics eventBusDiagnostics,
            IRequestAuthenticator auth) {
        return RouterFunctions.route()
                .GET("/health", req -> ServerResponse.ok()
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(new HealthReportDto("Healthy", 0.05, List.of())))
                .GET("/ready", req -> evaluateReadiness(jdbcTemplate))
                .GET("/api/system/architecture", req -> ServerResponse.ok()
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(buildArchitecturePayload(config, registeredSchemas, eventBusDiagnostics)))
                .GET("/api/system/demo-personas", req -> config.seedDemoData() && !config.isOidcMode()
                        ? ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).body(DemoPersonasCatalog.ALL)
                        : ServerResponse.notFound().build())
                .POST("/api/system/event-bus/dead-letters/{id}/replay", req ->
                        AppFunctionalRoutes.guarded(req, auth, "system:read", (r, u) -> {
                            UUID id = AppFunctionalRoutes.pathUuid(r, "id");
                            boolean replayed = eventBusDiagnostics.replayDeadLetter(id);
                            return replayed
                                    ? ServerResponse.noContent().build()
                                    : ServerResponse.status(HttpStatus.NOT_FOUND).build();
                        }))
                .GET("/openapi/v1.json", req -> ServerResponse.ok()
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(buildOpenApiSpec()))
                .build();
    }

    private static ServerResponse evaluateReadiness(JdbcTemplate jdbc) {
        long totalStart = System.nanoTime();
        List<HealthCheckEntry> checks = new ArrayList<>(REQUIRED_SCHEMAS.size());
        boolean allHealthy = true;

        for (String schema : REQUIRED_SCHEMAS) {
            long start = System.nanoTime();
            try {
                Boolean exists = jdbc.queryForObject(
                        "SELECT EXISTS(SELECT 1 FROM information_schema.schemata WHERE schema_name = ?)",
                        Boolean.class,
                        schema);
                double ms = round2((System.nanoTime() - start) / 1_000_000.0);
                if (Boolean.TRUE.equals(exists)) {
                    checks.add(new HealthCheckEntry("schema:" + schema, "Healthy", ms, null));
                } else {
                    allHealthy = false;
                    checks.add(new HealthCheckEntry("schema:" + schema, "Unhealthy", ms, "Schema missing"));
                }
            } catch (Exception ex) {
                allHealthy = false;
                double ms = round2((System.nanoTime() - start) / 1_000_000.0);
                checks.add(new HealthCheckEntry("schema:" + schema, "Unhealthy", ms, ex.getMessage()));
            }
        }

        double totalMs = round2((System.nanoTime() - totalStart) / 1_000_000.0);
        HealthReportDto report = new HealthReportDto(allHealthy ? "Healthy" : "Unhealthy", totalMs, checks);
        return ServerResponse.status(allHealthy ? HttpStatus.OK : HttpStatus.SERVICE_UNAVAILABLE)
                .contentType(MediaType.APPLICATION_JSON)
                .body(report);
    }

    private static Map<String, Object> buildArchitecturePayload(
            AppEnvironmentConfig config,
            List<RegisteredModuleSchema> schemas,
            IEventBusDiagnostics diagnostics) {
        List<RegisteredModuleSchema> sortedModules = schemas.stream()
                .sorted(Comparator.comparing(RegisteredModuleSchema::moduleName))
                .toList();

        Map<String, Object> authMap = new LinkedHashMap<>();
        authMap.put("mode", config.authMode());
        authMap.put("authorizationModel", "In-App RBAC");
        authMap.put("oidcAuthority", config.isOidcMode() ? config.oidcAuthority() : null);

        String endpoint = config.otlpReportedEndpoint();
        Map<String, Object> otelMap = new LinkedHashMap<>();
        otelMap.put("otlpExporterEnabled", endpoint != null && !endpoint.isBlank());
        otelMap.put("otlpEndpoint", (endpoint != null && !endpoint.isBlank()) ? endpoint : null);
        otelMap.put("signals", OTEL_SIGNALS);

        Map<String, Object> root = new LinkedHashMap<>();
        root.put("service", "Modular Monolith");
        root.put("runtime", "Java 27 (Spring Boot + Virtual Threads)");
        root.put("databaseEngine", "PostgreSQL 18 (Schema-per-Module)");
        root.put("messagingTransport",
                "Java 27 Virtual Threads + Bounded LinkedBlockingQueue Topic Pub/Sub + Transactional Outbox/Inbox");
        root.put("authentication", authMap);
        root.put("openTelemetry", otelMap);
        root.put("modules", sortedModules);
        root.put("eventBus", diagnostics.getSnapshot());
        return root;
    }

    private static Map<String, Object> buildOpenApiSpec() {
        Map<String, Object> paths = new LinkedHashMap<>();
        for (String route : List.of(
                "/health", "/ready", "/api/system/architecture", "/api/system/demo-personas",
                "/api/system/event-bus/dead-letters/{id}/replay",
                "/api/users/register", "/api/users/login", "/api/users/me", "/api/users",
                "/api/users/me/profile", "/api/users/{id}/role",
                "/api/catalog/categories", "/api/catalog/products", "/api/catalog/products/{id}",
                "/api/catalog/products/{id}/publish", "/api/catalog/products/{id}/price",
                "/api/catalog/products/{id}/discontinue",
                "/api/inventory/stock", "/api/inventory/stock/{productId}",
                "/api/inventory/stock/{productId}/restock", "/api/inventory/stock/{productId}/adjust",
                "/api/inventory/movements", "/api/inventory/purchase-orders",
                "/api/inventory/purchase-orders/{id}/receive", "/api/inventory/purchase-orders/{id}/cancel",
                "/api/orders", "/api/orders/{id}", "/api/orders/overview", "/api/orders/{id}/cancel",
                "/api/shipments", "/api/shipments/{id}", "/api/shipments/{id}/start-picking",
                "/api/shipments/{id}/pack", "/api/shipments/{id}/dispatch", "/api/shipments/{id}/deliver")) {
            paths.put(route, Map.of());
        }
        return Map.of(
                "openapi", "3.0.3",
                "info", Map.of(
                        "title", "Modular Monolith API (Java 27)",
                        "version", "1.0.0"),
                "paths", paths);
    }

    private static double round2(double val) {
        return Math.round(val * 100.0) / 100.0;
    }
}
