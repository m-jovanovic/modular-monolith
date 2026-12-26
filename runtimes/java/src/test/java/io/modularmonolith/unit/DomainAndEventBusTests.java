package io.modularmonolith.unit;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import io.modularmonolith.api.SystemEndpoints;
import io.modularmonolith.common.AppEnvironmentConfig;
import io.modularmonolith.common.auth.Argon2idPasswordHasher;
import io.modularmonolith.common.eventbus.DeadLetterItem;
import io.modularmonolith.common.eventbus.EventBusDiagnostics;
import io.modularmonolith.common.eventbus.EventBusOptions;
import io.modularmonolith.common.eventbus.EventBusSnapshot;
import io.modularmonolith.common.eventbus.EventBusSubscriptions;
import io.modularmonolith.common.eventbus.IIntegrationEvent;
import io.modularmonolith.common.eventbus.IIntegrationEventHandler;
import io.modularmonolith.common.eventbus.InMemoryEventBus;
import io.modularmonolith.common.eventbus.SubscriptionDispatcher;
import io.modularmonolith.common.outbox.OutboxDiagnostics;
import io.modularmonolith.common.outbox.OutboxSerializer;
import io.modularmonolith.common.telemetry.TraceContext;
import io.modularmonolith.modules.inventory.features.GetStockItems.StockItemResponse;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

class DomainAndEventBusTests {
    private static final Instant NOW = Instant.parse("2026-12-03T12:00:00Z");

    public record AlphaTopicIntegrationEvent(UUID id, Instant occurredOnUtc, String payload)
            implements IIntegrationEvent {
    }

    public record BetaTopicIntegrationEvent(UUID id, Instant occurredOnUtc, int value)
            implements IIntegrationEvent {
    }

    public record UnsubscribedTopicIntegrationEvent(UUID id, Instant occurredOnUtc)
            implements IIntegrationEvent {
    }

    @Test
    void argon2idMatchesCanonicalCrossRuntimeVector() {
        Argon2idPasswordHasher hasher = new Argon2idPasswordHasher();
        byte[] salt = HexFormat.of().parseHex("000102030405060708090A0B0C0D0E0F");
        String expectedArgon2id =
                "$argon2id$v=19$m=19456,t=2,p=1$AAECAwQFBgcICQoLDA0ODw$hFDIdEJ2XZhoZoy4PXLzYUEuMaEMBvk96XyNVwczjpY";

        String encoded = hasher.hashWithSalt("Demo!Admin123", salt);
        assertEquals(expectedArgon2id, encoded);
        assertTrue(hasher.verify("Demo!Admin123", expectedArgon2id));
        assertFalse(hasher.verify("WrongPassword!", expectedArgon2id));

        assertFalse(hasher.verify("Demo!Admin123", encoded.replace("argon2id", "unsupported")));
    }

    @Test
    void connectionStringParserHandlesPostgresUrlAndAdoNetKeyValueFormats() {
        AppEnvironmentConfig.DatabaseConnectionSpec fromUrl =
                AppEnvironmentConfig.parseDatabaseConnection(
                        "postgres://modular_monolith_u:secret_pw@dbhost:15435/modular_monolith_db", null);
        assertEquals("jdbc:postgresql://dbhost:15435/modular_monolith_db", fromUrl.jdbcUrl());
        assertEquals("modular_monolith_u", fromUrl.username());
        assertEquals("secret_pw", fromUrl.password());

        AppEnvironmentConfig.DatabaseConnectionSpec fromAdo =
                AppEnvironmentConfig.parseDatabaseConnection(
                        null,
                        "Host=postgres;Port=5432;Database=modular_monolith;Username=modular_monolith;Password=modular_monolith_dev_password;Include Error Detail=true");
        assertEquals("jdbc:postgresql://postgres:5432/modular_monolith", fromAdo.jdbcUrl());
        assertEquals("modular_monolith", fromAdo.username());
        assertEquals("modular_monolith_dev_password", fromAdo.password());
    }

    @Test
    void traceContextAndJacksonSerializationFollowWireContracts() throws Exception {
        String incoming = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";
        try (TraceContext.SpanScope span = TraceContext.startSpan(
                "test-op", TraceContext.SpanKind.SERVER, incoming, Map.of())) {
            assertEquals("4bf92f3577b34da6a3ce929d0e0e4736", span.context().traceId());
            assertNotNull(TraceContext.currentTraceParent());
        }

        ObjectMapper om = OutboxSerializer.createObjectMapper();
        StockItemResponse stockDto = new StockItemResponse(
                UUID.randomUUID(), UUID.randomUUID(), "SKU-1", "Node", 5, 3, 2, 2, true, false, NOW);
        JsonNode json = om.readTree(om.writeValueAsString(stockDto));
        assertTrue(json.get("isLowStock").asBoolean());
        assertFalse(json.get("isDiscontinued").asBoolean());
        assertEquals("2026-12-03T12:00:00Z", json.get("updatedAtUtc").asString());

        JsonNode numNode = om.readTree(om.writeValueAsString(Map.of("unitPrice", new BigDecimal("1250.50"))));
        assertTrue(numNode.get("unitPrice").isNumber());
    }

    @Test
    void channelEventBusIsolatesTopicsRetriesDeadLettersAndReplaysCleanly() {
        List<String> alphaOne = new CopyOnWriteArrayList<>();
        List<String> alphaRecovered = new CopyOnWriteArrayList<>();
        List<Integer> betaVals = new CopyOnWriteArrayList<>();
        AtomicInteger flakyRemaining = new AtomicInteger(2);

        EventBusSubscriptions registry = new EventBusSubscriptions();
        registry.subscribe(AlphaTopicIntegrationEvent.class, "alpha.one", "AlphaConsumerOne",
                new IIntegrationEventHandler<>() {
                    @Override
                    public Class<AlphaTopicIntegrationEvent> eventType() {
                        return AlphaTopicIntegrationEvent.class;
                    }

                    @Override
                    public void handle(AlphaTopicIntegrationEvent ev) {
                        alphaOne.add(ev.payload());
                    }
                });

        registry.subscribe(AlphaTopicIntegrationEvent.class, "alpha.flaky", "FlakyAlphaConsumer",
                new IIntegrationEventHandler<>() {
                    @Override
                    public Class<AlphaTopicIntegrationEvent> eventType() {
                        return AlphaTopicIntegrationEvent.class;
                    }

                    @Override
                    public void handle(AlphaTopicIntegrationEvent ev) {
                        if (flakyRemaining.getAndDecrement() > 0) {
                            throw new IllegalStateException("Simulated transient failure");
                        }
                        alphaRecovered.add(ev.payload());
                    }
                });

        registry.subscribe(BetaTopicIntegrationEvent.class, "beta.consumer", "BetaConsumer",
                new IIntegrationEventHandler<>() {
                    @Override
                    public Class<BetaTopicIntegrationEvent> eventType() {
                        return BetaTopicIntegrationEvent.class;
                    }

                    @Override
                    public void handle(BetaTopicIntegrationEvent ev) {
                        betaVals.add(ev.value());
                    }
                });

        Logger eventBusLogger = (Logger) org.slf4j.LoggerFactory.getLogger(InMemoryEventBus.class);
        Level prevEventBusLogLevel = eventBusLogger.getLevel();
        eventBusLogger.setLevel(Level.OFF);
        SubscriptionDispatcher dispatcher = new SubscriptionDispatcher(new EventBusOptions(64, 2, 10));
        try (InMemoryEventBus bus = new InMemoryEventBus(registry, dispatcher, 64)) {
            EventBusDiagnostics diagnostics = new EventBusDiagnostics(bus, registry, dispatcher);
            bus.start();
            assertEquals("in-memory", bus.transportName());

            bus.publish(new UnsubscribedTopicIntegrationEvent(UUID.randomUUID(), NOW));
            assertThrows(IllegalStateException.class,
                    () -> bus.publish(new AlphaTopicIntegrationEvent(UUID.randomUUID(), NOW, "order-42")));

            assertTrue(diagnostics.waitForIdle(Duration.ofSeconds(5)));

            assertEquals(List.of("order-42"), alphaOne);
            assertTrue(alphaRecovered.isEmpty());
            assertTrue(betaVals.isEmpty());

            EventBusSnapshot snap = diagnostics.snapshot();
            assertEquals("in-memory", snap.transport());
            assertEquals(2L, snap.totalPublished());
            assertEquals(1L, snap.totalDelivered());
            assertEquals(1L, snap.totalRetried());
            assertEquals(1L, snap.totalDeadLettered());
            assertEquals(1, diagnostics.deadLetters().size());

            DeadLetterItem dl = diagnostics.deadLetters().get(0);
            assertEquals("alpha.flaky", dl.subscriptionName());
            assertEquals(2, dl.attempts());

            // A replay that fails again reports the handler's error and keeps the dead letter and its id.
            SystemEndpoints system = new SystemEndpoints(
                    new AppEnvironmentConfig(Map.of("ASPNETCORE_ENVIRONMENT", "Development")), mock(JdbcTemplate.class),
                    List.of(), diagnostics, new OutboxDiagnostics(List.of()), mock(RequestMappingHandlerMapping.class));
            flakyRemaining.set(2);
            ResponseEntity<Object> failedReplay = system.replay(dl.id().toString());
            assertEquals(HttpStatus.CONFLICT, failedReplay.getStatusCode());
            assertEquals(Map.of(
                    "type", "https://tools.ietf.org/html/rfc7231#section-6.5.8",
                    "title", "EventBus.ReplayFailed",
                    "status", 409,
                    "detail", "The handler failed again: Simulated transient failure"), failedReplay.getBody());
            assertEquals(List.of(dl.id()), diagnostics.deadLetters().stream().map(DeadLetterItem::id).toList());
            assertEquals(HttpStatus.NOT_FOUND, system.replay(UUID.randomUUID().toString()).getStatusCode());

            // The in-memory bus has no broker dead-letter queue, so there is nothing to redrive.
            assertEquals(Map.of("moved", 0), system.redrive("alpha.flaky").getBody());
            assertEquals(HttpStatus.NOT_FOUND, system.redrive("nobody.listens").getStatusCode());
            assertTrue(snap.subscriptions().stream().allMatch(s -> s.deadLetterQueueMessages() == 0));

            flakyRemaining.set(0);
            assertEquals(HttpStatus.NO_CONTENT, system.replay(dl.id().toString()).getStatusCode());
            assertTrue(diagnostics.waitForIdle(Duration.ofSeconds(5)));

            assertEquals(List.of("order-42"), alphaRecovered);
            assertEquals(1, alphaOne.size());
            assertTrue(diagnostics.deadLetters().isEmpty());

            flakyRemaining.set(4);
            var repeated = new AlphaTopicIntegrationEvent(UUID.randomUUID(), NOW, "same-delivery");
            assertThrows(IllegalStateException.class, () -> bus.publish(repeated));
            var deadLetterId = diagnostics.deadLetters().getFirst().id();
            assertThrows(IllegalStateException.class, () -> bus.publish(repeated));
            assertEquals(List.of(deadLetterId), diagnostics.deadLetters().stream().map(DeadLetterItem::id).toList());
            bus.publish(repeated);
            assertTrue(diagnostics.deadLetters().isEmpty());
        } finally {
            eventBusLogger.setLevel(prevEventBusLogLevel);
        }
    }
}
