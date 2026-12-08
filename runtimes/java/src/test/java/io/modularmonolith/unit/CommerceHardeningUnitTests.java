package io.modularmonolith.unit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.modularmonolith.modules.inventory.domain.stock.StockItem;
import io.modularmonolith.modules.inventory.domain.stock.StockMovement;
import io.modularmonolith.modules.inventory.features.DemoOpeningStock;
import io.modularmonolith.modules.orders.database.OrdersDb;
import io.modularmonolith.modules.orders.domain.orders.Order;
import io.modularmonolith.modules.orders.domain.orders.OrderErrors;
import io.modularmonolith.modules.orders.domain.orders.OrderLineSnapshot;
import io.modularmonolith.modules.orders.domain.orders.OrderStatus;
import io.modularmonolith.modules.shipments.domain.shipments.Shipment;
import io.modularmonolith.modules.shipments.domain.shipments.ShipmentDispatchedDomainEvent;
import io.modularmonolith.modules.shipments.domain.shipments.ShipmentFulfilmentStartedDomainEvent;
import io.modularmonolith.modules.shipments.domain.shipments.ShipmentItemInput;
import java.math.BigDecimal;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/** Commerce hardening: opening stock, idempotent orders, the fulfilment cancel lock and late dispatch. */
class CommerceHardeningUnitTests {
    private static final Instant NOW = Instant.parse("2026-12-08T10:00:00Z");
    private static final Pattern ORDER_NUMBER = Pattern.compile("^ORD-\\d{8}-[0-9A-F]{12}$");
    private static final Pattern SHIPMENT_NUMBER = Pattern.compile("^SHP-\\d{8}-[0-9A-F]{12}$");

    @Test
    void demoOpeningStockAppliesOnlyWhenEnabled() {
        DemoOpeningStock stock = new DemoOpeningStock();
        assertEquals(new DemoOpeningStock.Level(0, 0), stock.levelFor("SRV-BLADE-X2"));
        stock.enable();
        assertEquals(new DemoOpeningStock.Level(18, 5), stock.levelFor("srv-blade-x2 "));
        assertEquals(new DemoOpeningStock.Level(2, 3), stock.levelFor("GPU-MOD-H200"));
        assertEquals(new DemoOpeningStock.Level(0, 0), stock.levelFor("UNKNOWN"));
        assertEquals(new DemoOpeningStock.Level(0, 0), stock.levelFor(null));
    }

    @Test
    void ordersRefuseCancellationOnceFulfilmentStartsAndKeepTheIdempotencyKey() {
        Order order = newOrder("  retry-1  ");
        assertTrue(ORDER_NUMBER.matcher(order.orderNumber()).matches(), order.orderNumber());
        assertEquals("retry-1", order.idempotencyKey());
        assertNull(newOrder("   ").idempotencyKey());
        assertNull(newOrder(null).idempotencyKey());

        order.confirmStock(NOW);
        Instant picked = NOW.plusSeconds(60);
        order.markFulfilmentStarted(picked);
        order.markFulfilmentStarted(picked.plusSeconds(60));
        assertEquals(picked, order.fulfilmentStartedAtUtc());
        var refused = order.cancel("Changed my mind", picked.plusSeconds(120));
        assertTrue(refused.isFailure());
        assertEquals(OrderErrors.FULFILMENT_STARTED, refused.error());
        assertEquals(OrderStatus.Confirmed, order.status());
    }

    @Test
    void shipmentsAnnounceFulfilmentOnceWhenTheyLeavePending() {
        Shipment picked = newShipment();
        assertTrue(SHIPMENT_NUMBER.matcher(picked.shipmentNumber()).matches(), picked.shipmentNumber());
        assertTrue(picked.startPicking(NOW).isSuccess());
        assertTrue(picked.markPacked(NOW).isSuccess());
        assertTrue(picked.dispatch(null, null, NOW).isSuccess());
        assertEquals(2, picked.domainEvents().size());
        assertInstanceOf(ShipmentFulfilmentStartedDomainEvent.class, picked.domainEvents().get(0));
        ShipmentDispatchedDomainEvent dispatched =
                assertInstanceOf(ShipmentDispatchedDomainEvent.class, picked.domainEvents().get(1));
        assertTrue(dispatched.trackingCode().matches("^TRK-[0-9A-F]{12}$"), dispatched.trackingCode());

        Shipment packedDirectly = newShipment();
        assertTrue(packedDirectly.markPacked(NOW).isSuccess());
        assertInstanceOf(ShipmentFulfilmentStartedDomainEvent.class, packedDirectly.domainEvents().get(0));

        Shipment dispatchedDirectly = newShipment();
        assertTrue(dispatchedDirectly.dispatch("UPS", "1z", NOW).isSuccess());
        assertEquals(2, dispatchedDirectly.domainEvents().size());
        assertInstanceOf(ShipmentFulfilmentStartedDomainEvent.class, dispatchedDirectly.domainEvents().get(0));
    }

    @Test
    void dispatchAfterReleaseTakesOnHandOnlyAndNeverGoesNegative() {
        StockItem item = StockItem.provision(UUID.randomUUID(), "rel-1", "Released", 10, 1, NOW).item();
        assertTrue(item.reserve(4, "ORD-OTHER", NOW).isSuccess());
        StockMovement movement = item.dispatchReleased(3, "SHP-LATE", NOW);
        assertEquals(-3, movement.quantityDelta());
        assertTrue(movement.reference().contains("after its order was cancelled"));
        assertEquals(7, item.quantityOnHand());
        assertEquals(4, item.quantityReserved());
        assertEquals(-7, item.dispatchReleased(50, "SHP-HUGE", NOW).quantityDelta());
        assertEquals(0, item.quantityOnHand());
        assertEquals(0, item.dispatchReleased(-2, "SHP-NEG", NOW).quantityDelta());
    }

    @Test
    void idempotencyKeyConflictsAreRecognisedThroughWrappers() {
        SQLException unique = new SQLException(
                "duplicate key value violates unique constraint \"ix_orders_customer_id_idempotency_key\"", "23505");
        assertTrue(OrdersDb.isIdempotencyKeyConflict(new RuntimeException(unique)));
        assertFalse(OrdersDb.isIdempotencyKeyConflict(new SQLException("pk_orders", "23505")));
        assertFalse(OrdersDb.isIdempotencyKeyConflict(
                new SQLException("ix_orders_customer_id_idempotency_key", "40001")));
        assertFalse(OrdersDb.isIdempotencyKeyConflict(new IllegalStateException("boom")));
        assertFalse(OrdersDb.isIdempotencyKeyConflict(null));
    }

    private static Order newOrder(String idempotencyKey) {
        return Order.create(UUID.randomUUID(), "Liam", null, "liam@example.com", "St", "City", "US", "10001", "USD",
                List.of(new OrderLineSnapshot(UUID.randomUUID(), "SKU-1", "Node", 2, new BigDecimal("10"))),
                NOW, idempotencyKey).value();
    }

    private static Shipment newShipment() {
        return Shipment.create(UUID.randomUUID(), "ORD-1", "Receiver", "St", "City", "US", "10001",
                List.of(new ShipmentItemInput(UUID.randomUUID(), "SKU-1", "Node", 1)), NOW);
    }
}
