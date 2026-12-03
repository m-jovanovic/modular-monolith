from __future__ import annotations

import unittest
from dataclasses import dataclass
from decimal import Decimal
from uuid import uuid4

from orbit.common.application import IntegrationEvent, trace_span
from orbit.common.domain import utc_now
from orbit.common.event_bus import (
    ChannelEventBus,
    TopicSubscriptionRegistry,
    build_topic_name,
)
from orbit.common.infrastructure import (
    Hs256JwtProvider,
    Pbkdf2PasswordHasher,
    parse_database_dsn,
)
from orbit.modules.catalog.domain import Product, ProductStatus
from orbit.modules.inventory.domain import StockItem
from orbit.modules.orders.domain import Order, OrderLineSnapshot, OrderStatus
from orbit.modules.shipments.domain import Shipment, ShipmentItemInput, ShipmentStatus
from orbit.modules.users.domain import Role, User


@dataclass(frozen=True)
class SampleOrderPlacedIntegrationEvent(IntegrationEvent):
    order_number: str


@dataclass(frozen=True)
class UnsubscribedCatalogUpdatedIntegrationEvent(IntegrationEvent):
    sku: str


class CryptoConfigAndTracingTests(unittest.TestCase):
    def test_pbkdf2_hmac_sha512_matches_canonical_cross_runtime_vector(self) -> None:
        hasher = Pbkdf2PasswordHasher()
        salt = bytes.fromhex("000102030405060708090A0B0C0D0E0F")
        encoded = hasher.hash_password("Orbit!Admin123", salt=salt)
        expected = (
            "AEE12FFC94473B57590DA31B7A88C652F54DEE2FFD43394DDEEC51F0F9B6C646-"
            "000102030405060708090A0B0C0D0E0F"
        )
        self.assertEqual(expected, encoded)
        self.assertTrue(hasher.verify_password("Orbit!Admin123", expected))
        self.assertFalse(hasher.verify_password("WrongPassword123", expected))
        self.assertFalse(hasher.verify_password("Orbit!Admin123", "malformed-hash"))

    def test_hs256_jwt_sign_and_verify_roundtrip(self) -> None:
        provider = Hs256JwtProvider(
            issuer="orbit-api",
            audience="orbit-web",
            secret_key="unit-test-super-secret-jwt-signing-key-2026!",
            expiration_minutes=60,
        )
        uid = uuid4()
        token = provider.create_token(uid, str(uid), "admin@orbit.io", ["Admin"])
        claims = provider.verify_token(token)
        self.assertIsNotNone(claims)
        assert claims is not None
        self.assertEqual(str(uid), claims["sub"])
        self.assertEqual("admin@orbit.io", claims["email"])
        self.assertEqual("orbit-api", claims["iss"])
        self.assertEqual("orbit-web", claims["aud"])

        wrong_provider = Hs256JwtProvider(
            issuer="orbit-api",
            audience="orbit-web",
            secret_key="different-secret-jwt-signing-key-000000000000!",
        )
        self.assertIsNone(wrong_provider.verify_token(token))

    def test_parse_database_dsn_handles_postgres_url_and_adonet_string(self) -> None:
        url = "postgres://orbit:pw@db:5432/orbit"
        self.assertEqual(url, parse_database_dsn(url, "Host=ignored;Database=ignored"))

        ado = "Host=postgres;Port=5432;Database=orbit_db;Username=orbit_u;Password=secret;Include Error Detail=true"
        dsn = parse_database_dsn(None, ado)
        self.assertIn("host='postgres'", dsn)
        self.assertIn("port='5432'", dsn)
        self.assertIn("dbname='orbit_db'", dsn)
        self.assertIn("user='orbit_u'", dsn)
        self.assertIn("password='secret'", dsn)
        self.assertNotIn("Include Error Detail", dsn)

    def test_w3c_traceparent_context_propagation(self) -> None:
        incoming = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"
        with trace_span("HTTP POST /api/orders", kind=2, parent_traceparent=incoming) as server_ctx:
            self.assertEqual("4bf92f3577b34da6a3ce929d0e0e4736", server_ctx.trace_id)
            self.assertNotEqual("00f067aa0ba902b7", server_ctx.span_id)
            with trace_span("publish order-placed", kind=4) as child_ctx:
                self.assertEqual(server_ctx.trace_id, child_ctx.trace_id)


class DomainInvariantsTests(unittest.TestCase):
    def test_user_creation_and_profile_update_domain_events(self) -> None:
        now = utc_now()
        res = User.create("  ADMIN@Orbit.IO ", " Elena ", " Vance ", "HASH", Role.ADMIN, now)
        self.assertTrue(res.is_success)
        user = res.value
        self.assertEqual("admin@orbit.io", user.email)
        self.assertEqual(1, len(user.domain_events))
        user.clear_domain_events()

        # Idempotent no-op when name unchanged
        user.update_profile("Elena", "Vance")
        self.assertEqual(0, len(user.domain_events))

        user.update_profile("Augusta", "King")
        self.assertEqual(1, len(user.domain_events))

    def test_catalog_product_lifecycle_transitions_and_guards(self) -> None:
        now = utc_now()
        bad = Product.create_draft(uuid4(), "SKU-1", "Node", "", Decimal("0"), "USD", 500, 10, 2, now)
        self.assertTrue(bad.is_failure)
        self.assertEqual("Catalog.NonPositivePrice", bad.error.code)

        draft_res = Product.create_draft(uuid4(), " sku-1 ", "Node", "", Decimal("1250.5"), "usd", 500, 10, 2, now)
        self.assertTrue(draft_res.is_success)
        product = draft_res.value
        self.assertEqual(ProductStatus.DRAFT, product.status)
        self.assertEqual("SKU-1", product.sku)

        self.assertTrue(product.publish(now).is_success)
        self.assertEqual(ProductStatus.ACTIVE, product.status)
        self.assertEqual("Catalog.AlreadyPublished", product.publish(now).error.code)

        product.clear_domain_events()
        self.assertTrue(product.update_price(Decimal("1300.00"), now).is_success)
        self.assertEqual(1, len(product.domain_events))

        self.assertTrue(product.discontinue(now).is_success)
        self.assertEqual(ProductStatus.DISCONTINUED, product.status)
        self.assertEqual("Catalog.CannotPublishDiscontinued", product.publish(now).error.code)
        self.assertEqual("Catalog.ProductDiscontinued", product.update_details("X", "", 100, now).error.code)

    def test_inventory_stock_reservation_low_stock_release_and_commit(self) -> None:
        now = utc_now()
        item, init_mov = StockItem.provision(uuid4(), "GPU-H200", "Tensor Card", 4, 2, now)
        self.assertIsNotNone(init_mov)
        self.assertEqual(4, item.available_quantity)

        # Over-reservation fails
        over = item.reserve(5, "ORB-1", now)
        self.assertTrue(over.is_failure)
        self.assertEqual("Inventory.InsufficientStock", over.error.code)

        # Reserving 3 leaves 1 <= reorder_threshold (2) -> raises LowStockDetectedDomainEvent
        res = item.reserve(3, "ORB-1", now)
        self.assertTrue(res.is_success)
        self.assertEqual(1, item.available_quantity)
        self.assertEqual(1, len(item.domain_events))

        # Cannot adjust on-hand below reserved (3)
        bad_adj = item.adjust(-2, None, "Cycle count", now)
        self.assertTrue(bad_adj.is_failure)
        self.assertEqual("Inventory.NegativeOnHand", bad_adj.error.code)

        # Commit 2 dispatched -> 2 on hand, 1 reserved; release 1 -> 2 on hand, 0 reserved
        item.commit_dispatch(2, "SHP-1", now)
        self.assertEqual(2, item.quantity_on_hand)
        self.assertEqual(1, item.quantity_reserved)

        item.release_reservation(1, "ORB-1", now)
        self.assertEqual(2, item.available_quantity)

    def test_order_and_shipment_state_machines(self) -> None:
        now = utc_now()
        pid = uuid4()
        order_res = Order.create(
            customer_id=uuid4(),
            customer_name="Liam O'Connor",
            customer_email="buyer@orbit.io",
            shipping_street="742 Evergreen Terrace",
            shipping_city="Austin",
            shipping_country="USA",
            shipping_postal_code="78701",
            currency="USD",
            line_snapshots=[OrderLineSnapshot(pid, "SW-400G", "Switch", 2, Decimal("1250.00"))],
            utc_now=now,
        )
        self.assertTrue(order_res.is_success)
        order = order_res.value
        self.assertTrue(order.order_number.startswith("ORB-"))
        self.assertEqual(Decimal("2500.00"), order.total_amount)
        self.assertEqual(OrderStatus.PENDING_STOCK, order.status)

        order.confirm_stock(now)
        self.assertEqual(OrderStatus.CONFIRMED, order.status)

        shipment = Shipment.create(
            order_id=order.id,
            order_number=order.order_number,
            recipient_name="Liam O'Connor",
            shipping_street="742 Evergreen Terrace",
            shipping_city="Austin",
            shipping_country="USA",
            shipping_postal_code="78701",
            items=[ShipmentItemInput(pid, "SW-400G", "Switch", 2)],
            utc_now=now,
        )
        self.assertTrue(shipment.shipment_number.startswith("SHP-"))
        self.assertTrue(shipment.start_picking(now).is_success)
        self.assertTrue(shipment.mark_packed(now).is_success)
        self.assertTrue(shipment.dispatch("DHL Express", None, now).is_success)
        self.assertEqual(ShipmentStatus.DISPATCHED, shipment.status)
        assert shipment.tracking_code is not None
        self.assertTrue(shipment.tracking_code.startswith("TRK-"))

        # Dispatched shipment cannot be cancelled
        self.assertTrue(shipment.cancel_before_dispatch(now).is_failure)
        self.assertTrue(shipment.confirm_delivery(now).is_success)
        self.assertEqual(ShipmentStatus.DELIVERED, shipment.status)

        order.mark_shipped("DHL Express", shipment.tracking_code, now)
        self.assertTrue(order.cancel("Too late", now).is_failure)
        order.mark_delivered(now)
        self.assertEqual(OrderStatus.DELIVERED, order.status)


class ChannelEventBusPubSubTests(unittest.IsolatedAsyncioTestCase):
    def test_build_topic_name_converts_integration_event_names_to_kebab_case(self) -> None:
        self.assertEqual("sample-order-placed", build_topic_name(SampleOrderPlacedIntegrationEvent))
        self.assertEqual("order-stock-reserved", build_topic_name("OrderStockReservedIntegrationEvent"))
        self.assertEqual("user-registered", build_topic_name("UserRegisteredIntegrationEvent"))

    async def test_topic_isolation_retries_and_dead_letter_replay(self) -> None:
        registry = TopicSubscriptionRegistry()
        healthy_received: list[str] = []
        flaky_attempts = 0
        poison_fail = True

        async def _healthy_sub(ev: IntegrationEvent) -> None:
            assert isinstance(ev, SampleOrderPlacedIntegrationEvent)
            healthy_received.append(ev.order_number)

        async def _flaky_sub(ev: IntegrationEvent) -> None:
            nonlocal flaky_attempts
            assert isinstance(ev, SampleOrderPlacedIntegrationEvent)
            flaky_attempts += 1
            if flaky_attempts < 2:
                raise RuntimeError("Transient DB timeout")

        async def _poison_sub(_ev: IntegrationEvent) -> None:
            if poison_fail:
                raise RuntimeError("Downstream schema unavailable")

        registry.subscribe(SampleOrderPlacedIntegrationEvent, "orders.healthy", "HealthyHandler", _healthy_sub)
        registry.subscribe(SampleOrderPlacedIntegrationEvent, "inventory.flaky", "FlakyHandler", _flaky_sub)
        registry.subscribe(SampleOrderPlacedIntegrationEvent, "shipments.poison", "PoisonHandler", _poison_sub)

        bus = ChannelEventBus(
            registry=registry,
            channel_capacity=32,
            max_delivery_attempts=3,
            initial_retry_delay_ms=5,
        )
        await bus.start()
        try:
            # Registry is now frozen -> late registration must raise
            with self.assertRaises(RuntimeError):
                registry.subscribe(SampleOrderPlacedIntegrationEvent, "late.sub", "LateHandler", _healthy_sub)

            # Unsubscribed topic publishes cleanly with 0 fan-out
            await bus.publish(UnsubscribedCatalogUpdatedIntegrationEvent(id=uuid4(), occurred_on_utc=utc_now(), sku="X"))
            await bus.publish(
                SampleOrderPlacedIntegrationEvent(id=uuid4(), occurred_on_utc=utc_now(), order_number="ORB-100")
            )
            self.assertTrue(await bus.wait_for_idle(3.0))

            snap = bus.get_snapshot()
            self.assertEqual(["ORB-100"], healthy_received)
            self.assertEqual(2, flaky_attempts)
            self.assertEqual(2, snap.total_published)
            self.assertEqual(2, snap.total_delivered)
            self.assertEqual(3, snap.total_retried)  # 1 retry on flaky + 2 retries on poison
            self.assertEqual(1, snap.total_dead_lettered)
            self.assertEqual(1, len(snap.dead_letters))

            # Fix poison handler and replay dead-letter
            poison_fail = False
            dl_id = snap.dead_letters[0].id
            self.assertTrue(await bus.replay_dead_letter(dl_id))
            self.assertTrue(await bus.wait_for_idle(3.0))

            after_replay = bus.get_snapshot()
            self.assertEqual(0, len(after_replay.dead_letters))
            self.assertEqual(3, after_replay.total_delivered)
        finally:
            await bus.stop()


if __name__ == "__main__":
    unittest.main()
