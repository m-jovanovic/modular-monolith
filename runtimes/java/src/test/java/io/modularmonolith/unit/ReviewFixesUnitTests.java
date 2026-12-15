package io.modularmonolith.unit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.modularmonolith.common.ValidationSupport;
import io.modularmonolith.common.domain.Money;
import io.modularmonolith.common.domain.Result;
import io.modularmonolith.common.web.MissingFieldDefaults;
import io.modularmonolith.modules.catalog.domain.products.Product;
import io.modularmonolith.modules.orders.domain.orders.Order;
import io.modularmonolith.modules.orders.domain.orders.OrderLineSnapshot;
import io.modularmonolith.modules.orders.domain.orders.OrderStatus;
import io.modularmonolith.modules.shipments.domain.shipments.OrderCancellation;
import io.modularmonolith.modules.shipments.domain.shipments.OrderCancellationAcceptedDomainEvent;
import io.modularmonolith.modules.shipments.domain.shipments.Shipment;
import io.modularmonolith.modules.shipments.domain.shipments.ShipmentStatus;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpInputMessage;
import tools.jackson.databind.json.JsonMapper;

/** Exact money, column limits and the cancellation Shipments decides. */
class ReviewFixesUnitTests {
    private static final Instant NOW = Instant.parse("2026-03-01T10:00:00Z");
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    record PriceBody(BigDecimal unitPrice) {
    }

    private static BigDecimal readPrice(String json) throws Exception {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        HttpInputMessage input = new HttpInputMessage() {
            @Override
            public InputStream getBody() {
                return new ByteArrayInputStream(bytes);
            }

            @Override
            public HttpHeaders getHeaders() {
                return new HttpHeaders();
            }
        };
        HttpInputMessage rewritten = new MissingFieldDefaults(MAPPER).beforeBodyRead(input, null, PriceBody.class, null);
        return MAPPER.readValue(rewritten.getBody().readAllBytes(), PriceBody.class).unitPrice();
    }

    private static Result<Order> order(BigDecimal unitPrice, int quantity) {
        return Order.create(UUID.randomUUID(), "Ada", null, "ada@example.com", "St", "City", "UK", "N1", "GBP",
                List.of(new OrderLineSnapshot(UUID.randomUUID(), "SKU-1", "Item", quantity, unitPrice)), NOW, null);
    }

    private static Shipment shipment() {
        return Shipment.create(UUID.randomUUID(), "ORD-1", "Ada", "St", "City", "UK", "N1", List.of(), NOW);
    }

    @Test
    void aRequestBodyKeepsEveryDigitOfAPrice() throws Exception {
        assertEquals(0, new BigDecimal("12.3450000000000001").compareTo(readPrice("{\"unitPrice\":12.3450000000000001}")));
        assertEquals(0, new BigDecimal("90071992547409.93").compareTo(readPrice("{\"unitPrice\":90071992547409.93}")));
        assertEquals(new BigDecimal("12.35"), Money.round(readPrice("{\"unitPrice\":12.3450000000000001}")));
    }

    @Test
    void pricesAreCheckedAsTheyAreStored() {
        assertEquals("UnitPrice.GreaterThan", ValidationSupport.create().money("UnitPrice", new BigDecimal("0.005"))
                .build().orElseThrow().errors().getFirst().code());
        assertEquals("UnitPrice.LessThanOrEqual", ValidationSupport.create()
                .money("UnitPrice", new BigDecimal("9999999999999999.995")).build().orElseThrow().errors().getFirst().code());
        assertEquals("UnitPrice.LessThanOrEqual", ValidationSupport.create()
                .money("UnitPrice", new BigDecimal("1e999999999")).build().orElseThrow().errors().getFirst().code());
        assertTrue(ValidationSupport.create().money("UnitPrice", Money.MAX).build().isEmpty());
        assertEquals(new BigDecimal("0.00"), Money.round(new BigDecimal("1e-999999999")));

        Result<Product> tooLarge = Product.createDraft(UUID.randomUUID(), "SKU-1", "Item", "", new BigDecimal("1e16"),
                "USD", 1, NOW);
        assertEquals("Catalog.PriceTooLarge", tooLarge.error().code());
        Product product = Product.createDraft(UUID.randomUUID(), "SKU-1", "Item", "", BigDecimal.TEN, "USD", 1, NOW).value();
        assertEquals("Catalog.NonPositivePrice", product.updatePrice(new BigDecimal("0.005"), NOW).error().code());
        assertEquals("Catalog.PriceTooLarge", product.updatePrice(new BigDecimal("1e16"), NOW).error().code());
    }

    @Test
    void anAmountBeyondTheColumnIsRefused() {
        assertEquals("Orders.AmountTooLarge", order(new BigDecimal("5000000000000000"), 2).error().code());
        assertTrue(order(Money.MAX, 1).isSuccess());
    }

    @Test
    void aCancellationWaitsForShipments() {
        Order accepted = order(BigDecimal.TEN, 1).value();
        accepted.clearDomainEvents();
        assertTrue(accepted.cancel("changed my mind", NOW).isSuccess());
        assertEquals(OrderStatus.CancellationPending, accepted.status());
        assertEquals(1, accepted.domainEvents().size());
        accepted.clearDomainEvents();
        assertTrue(accepted.cancel("again", NOW).isSuccess());
        assertTrue(accepted.domainEvents().isEmpty());
        accepted.confirmStock(NOW);
        accepted.rejectNoStock("late", NOW);
        assertEquals(OrderStatus.CancellationPending, accepted.status());
        accepted.confirmCancellation(NOW);
        assertEquals(OrderStatus.Cancelled, accepted.status());

        List<Consumer<Order>> refusals = List.of(
                o -> o.markFulfilmentStarted(NOW),
                o -> o.markShipped("DHL", "TRK-1", NOW),
                o -> o.markDelivered(NOW));
        for (Consumer<Order> refuse : refusals) {
            Order refused = order(BigDecimal.TEN, 1).value();
            assertTrue(refused.cancel("changed my mind", NOW).isSuccess());
            refuse.accept(refused);
            assertNotEquals(OrderStatus.CancellationPending, refused.status());
            assertNull(refused.cancellationReason());
            refused.confirmCancellation(NOW);
            assertNotEquals(OrderStatus.Cancelled, refused.status());
        }
    }

    @Test
    void shipmentsAcceptsACancellationOnlyBeforePicking() {
        OrderCancellation none = OrderCancellation.decide(UUID.randomUUID(), "ORD-1", Optional.empty(), NOW).orElseThrow();
        assertTrue(none.domainEvents().getFirst() instanceof OrderCancellationAcceptedDomainEvent);

        Shipment pending = shipment();
        assertTrue(OrderCancellation.decide(pending.orderId(), "ORD-1", Optional.of(pending), NOW).isPresent());
        assertEquals(ShipmentStatus.Cancelled, pending.status());

        Shipment picking = shipment();
        assertTrue(picking.startPicking(NOW).isSuccess());
        assertTrue(OrderCancellation.decide(picking.orderId(), "ORD-1", Optional.of(picking), NOW).isEmpty());
        assertEquals(ShipmentStatus.Picking, picking.status());
    }
}
