package io.orbit.unit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import io.orbit.common.application.DeadLetterItem;
import io.orbit.common.application.EventBusDiagnosticsSnapshot;
import io.orbit.common.application.IIntegrationEvent;
import io.orbit.common.application.IIntegrationEventHandler;
import io.orbit.common.application.TraceContext;
import io.orbit.common.domain.ErrorType;
import io.orbit.common.domain.Result;
import io.orbit.common.eventbus.ChannelEventBus;
import io.orbit.common.eventbus.EventBusOptions;
import io.orbit.common.eventbus.TopicSubscriptionRegistry;
import io.orbit.common.infrastructure.Argon2idPasswordHasher;
import io.orbit.common.infrastructure.OrbitEnvironmentConfig;
import io.orbit.common.infrastructure.OrbitJwtCodec;
import io.orbit.common.infrastructure.OutboxSerializer;
import io.orbit.modules.catalog.domain.products.Product;
import io.orbit.modules.catalog.domain.products.ProductDiscontinuedDomainEvent;
import io.orbit.modules.catalog.domain.products.ProductPriceUpdatedDomainEvent;
import io.orbit.modules.catalog.domain.products.ProductPublishedDomainEvent;
import io.orbit.modules.catalog.domain.products.ProductStatus;
import io.orbit.modules.inventory.application.stock.getstockitems.StockItemResponse;
import io.orbit.modules.inventory.domain.stock.LowStockDetectedDomainEvent;
import io.orbit.modules.inventory.domain.stock.StockItem;
import io.orbit.modules.inventory.domain.stock.StockMovement;
import io.orbit.modules.inventory.integrationevents.OrderStockReservedIntegrationEvent;
import io.orbit.modules.orders.domain.orders.Order;
import io.orbit.modules.orders.domain.orders.OrderLineSnapshot;
import io.orbit.modules.orders.domain.orders.OrderStatus;
import io.orbit.modules.shipments.domain.shipments.Shipment;
import io.orbit.modules.shipments.domain.shipments.ShipmentItemInput;
import io.orbit.modules.shipments.domain.shipments.ShipmentStatus;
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
    void argon2idAndLegacyPbkdf2MatchCanonicalCrossRuntimeVectors() {
        Argon2idPasswordHasher hasher = new Argon2idPasswordHasher();
        byte[] salt = HexFormat.of().parseHex("000102030405060708090A0B0C0D0E0F");
        String expectedArgon2id =
                "$argon2id$v=19$m=19456,t=2,p=1$AAECAwQFBgcICQoLDA0ODw$ZQGE5cINHkJEr8WLJJ+pZuuJIGyZXKzd6vwppSnqIYE";

        String encoded = hasher.hashWithSalt("Orbit!Admin123", salt);
        assertEquals(expectedArgon2id, encoded);
        assertTrue(hasher.verify("Orbit!Admin123", expectedArgon2id));
        assertFalse(hasher.verify("WrongPassword!", expectedArgon2id));
        assertFalse(hasher.needsRehash(expectedArgon2id));

        // Legacy PBKDF2-HMAC-SHA512 vector stays verifiable for transparent login upgrade
        String legacyPbkdf2 =
                "AEE12FFC94473B57590DA31B7A88C652F54DEE2FFD43394DDEEC51F0F9B6C646-000102030405060708090A0B0C0D0E0F";
        assertTrue(hasher.verify("Orbit!Admin123", legacyPbkdf2));
        assertFalse(hasher.verify("WrongPassword!", legacyPbkdf2));
        assertTrue(hasher.needsRehash(legacyPbkdf2));
    }

    @Test
    void connectionStringParserHandlesPostgresUrlAndAdoNetKeyValueFormats() {
        OrbitEnvironmentConfig.DatabaseConnectionSpec fromUrl =
                OrbitEnvironmentConfig.parseDatabaseConnection(
                        "postgres://orbit_u:secret_pw@dbhost:15435/orbit_db", null);
        assertEquals("jdbc:postgresql://dbhost:15435/orbit_db", fromUrl.jdbcUrl());
        assertEquals("orbit_u", fromUrl.username());
        assertEquals("secret_pw", fromUrl.password());

        OrbitEnvironmentConfig.DatabaseConnectionSpec fromAdo =
                OrbitEnvironmentConfig.parseDatabaseConnection(
                        null,
                        "Host=postgres;Port=5432;Database=orbit;Username=orbit;Password=orbit_dev_password;Include Error Detail=true");
        assertEquals("jdbc:postgresql://postgres:5432/orbit", fromAdo.jdbcUrl());
        assertEquals("orbit", fromAdo.username());
        assertEquals("orbit_dev_password", fromAdo.password());
    }

    @Test
    void jwtCodecTraceContextAndJacksonSerializationFollowWireContracts() throws Exception {
        OrbitEnvironmentConfig cfg = new OrbitEnvironmentConfig(Map.of(
                "Jwt__SecretKey", "unit-test-jwt-secret-key-at-least-64-bytes-long-for-hs512-tests!",
                "Jwt__Issuer", "orbit-api",
                "Jwt__Audience", "orbit-web"));
        OrbitJwtCodec codec = new OrbitJwtCodec(cfg);
        UUID uid = UUID.randomUUID();
        String token = codec.createToken(uid, uid.toString(), "admin@orbit.io", List.of("Admin"));
        OrbitJwtCodec.VerifiedClaims verified = codec.verifyToken(token).orElseThrow();
        assertEquals(uid.toString(), verified.subject());
        assertEquals("admin@orbit.io", verified.email());
        assertTrue(verified.roles().contains("Admin"));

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
    void domainAggregatesEnforceLifecyclePricingStockAndCancellationInvariants() {
        assertEquals("order-stock-reserved",
                TopicSubscriptionRegistry.buildTopicName(OrderStockReservedIntegrationEvent.class));

        Result<Product> zeroPrice = Product.createDraft(
                UUID.randomUUID(), "sku-1", "Blade", "Desc", BigDecimal.ZERO, "USD", 1000, 10, 2, NOW);
        assertTrue(zeroPrice.isFailure());

        Product product = Product.createDraft(
                UUID.randomUUID(), "srv-01", "Blade", "Desc", new BigDecimal("1500.00"), "usd", 5000, 10, 2, NOW)
                .value();
        assertEquals("SRV-01", product.sku());
        assertEquals(ProductStatus.Draft, product.status());

        assertTrue(product.publish(NOW).isSuccess());
        assertEquals(ProductStatus.Active, product.status());
        assertTrue(product.domainEvents().stream().anyMatch(ProductPublishedDomainEvent.class::isInstance));

        product.clearDomainEvents();
        assertTrue(product.updatePrice(new BigDecimal("1650.00"), NOW).isSuccess());
        assertTrue(product.domainEvents().stream().anyMatch(ProductPriceUpdatedDomainEvent.class::isInstance));

        assertTrue(product.discontinue(NOW).isSuccess());
        assertEquals(ProductStatus.Discontinued, product.status());
        assertTrue(product.domainEvents().stream().anyMatch(ProductDiscontinuedDomainEvent.class::isInstance));
        assertTrue(product.publish(NOW).isFailure());
        assertTrue(product.updatePrice(new BigDecimal("1800.00"), NOW).isFailure());

        StockItem stock = StockItem.provision(UUID.randomUUID(), "GPU-01", "Tensor Card", 5, 2, NOW).item();
        Result<StockMovement> reserved = stock.reserve(3, "ORB-1001", NOW);
        assertTrue(reserved.isSuccess());
        assertEquals(2, stock.availableQuantity());
        assertTrue(stock.domainEvents().stream().anyMatch(LowStockDetectedDomainEvent.class::isInstance));

        Result<StockMovement> overReserve = stock.reserve(3, "ORB-1002", NOW);
        assertTrue(overReserve.isFailure());
        assertEquals(ErrorType.CONFLICT, overReserve.error().type());

        stock.commitDispatch(2, "SHP-1001", NOW);
        assertEquals(3, stock.quantityOnHand());
        assertEquals(1, stock.quantityReserved());

        stock.releaseReservation(1, "ORB-1001", NOW);
        assertEquals(0, stock.quantityReserved());
        assertEquals(3, stock.availableQuantity());

        Order order = Order.create(
                UUID.randomUUID(), "Liam Buyer", "Liam Buyer", "buyer@orbit.io",
                "100 Market St", "Austin", "USA", "78701", "USD",
                List.of(new OrderLineSnapshot(UUID.randomUUID(), "SRV-1", "Blade", 2, new BigDecimal("1000.00"))),
                NOW).value();
        assertEquals(new BigDecimal("2000.00"), order.totalAmount());
        order.confirmStock(NOW);
        order.markShipped("DHL", "TRK-999", NOW);
        assertEquals(OrderStatus.Shipped, order.status());
        assertEquals(ErrorType.CONFLICT, order.cancel("Too late", NOW).error().type());

        Shipment shipment = Shipment.create(
                order.id(), order.orderNumber(), "Liam Buyer",
                "100 Market St", "Austin", "USA", "78701",
                List.of(new ShipmentItemInput(UUID.randomUUID(), "SRV-1", "Blade", 2)), NOW);
        assertTrue(shipment.startPicking(NOW).isSuccess());
        assertTrue(shipment.markPacked(NOW).isSuccess());
        assertTrue(shipment.dispatch("DHL", null, NOW).isSuccess());
        assertTrue(shipment.trackingCode().startsWith("TRK-"));
        assertTrue(shipment.cancelBeforeDispatch(NOW).isFailure());
        assertTrue(shipment.confirmDelivery(NOW).isSuccess());
        assertEquals(ShipmentStatus.Delivered, shipment.status());
    }

    @Test
    void channelEventBusIsolatesTopicsRetriesDeadLettersAndReplaysCleanly() {
        List<String> alphaOne = new CopyOnWriteArrayList<>();
        List<String> alphaRecovered = new CopyOnWriteArrayList<>();
        List<Integer> betaVals = new CopyOnWriteArrayList<>();
        AtomicInteger flakyRemaining = new AtomicInteger(2);

        TopicSubscriptionRegistry registry = new TopicSubscriptionRegistry();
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

        Logger eventBusLogger = (Logger) org.slf4j.LoggerFactory.getLogger(ChannelEventBus.class);
        Level prevEventBusLogLevel = eventBusLogger.getLevel();
        eventBusLogger.setLevel(Level.OFF);
        try (ChannelEventBus bus = new ChannelEventBus(registry, new EventBusOptions(64, 2, 10))) {
            bus.start();

            bus.publish(new UnsubscribedTopicIntegrationEvent(UUID.randomUUID(), NOW));
            assertThrows(IllegalStateException.class,
                    () -> bus.publish(new AlphaTopicIntegrationEvent(UUID.randomUUID(), NOW, "order-42")));

            assertTrue(bus.waitForIdle(Duration.ofSeconds(5)));

            assertEquals(List.of("order-42"), alphaOne);
            assertTrue(alphaRecovered.isEmpty());
            assertTrue(betaVals.isEmpty());

            EventBusDiagnosticsSnapshot snap = bus.getSnapshot();
            assertEquals(2L, snap.totalPublished());
            assertEquals(1L, snap.totalDelivered());
            assertEquals(1L, snap.totalRetried());
            assertEquals(1L, snap.totalDeadLettered());
            assertEquals(1, snap.deadLetters().size());

            DeadLetterItem dl = snap.deadLetters().get(0);
            assertEquals("alpha.flaky", dl.subscriptionName());
            assertEquals(2, dl.attempts());

            assertTrue(bus.replayDeadLetter(dl.id()));
            assertTrue(bus.waitForIdle(Duration.ofSeconds(5)));

            assertEquals(List.of("order-42"), alphaRecovered);
            assertEquals(1, alphaOne.size());
            assertTrue(bus.getSnapshot().deadLetters().isEmpty());

            flakyRemaining.set(4);
            var repeated = new AlphaTopicIntegrationEvent(UUID.randomUUID(), NOW, "same-delivery");
            assertThrows(IllegalStateException.class, () -> bus.publish(repeated));
            var deadLetterId = bus.getSnapshot().deadLetters().getFirst().id();
            assertThrows(IllegalStateException.class, () -> bus.publish(repeated));
            assertEquals(List.of(deadLetterId), bus.getSnapshot().deadLetters().stream().map(DeadLetterItem::id).toList());
            bus.publish(repeated);
            assertTrue(bus.getSnapshot().deadLetters().isEmpty());
        } finally {
            eventBusLogger.setLevel(prevEventBusLogLevel);
        }
    }
}
