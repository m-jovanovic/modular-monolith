from __future__ import annotations

import asyncio
import base64
import io
import json
import logging
import os
import re
import time
import unittest
import urllib.request
from dataclasses import dataclass
from datetime import UTC, datetime, timedelta, timezone
from decimal import Decimal
from types import SimpleNamespace
from typing import Any
from unittest.mock import patch
from uuid import UUID, uuid4

from modular_monolith.common.auth import (
    Argon2idPasswordHasher,
    AuthContext,
    Hs512JwtProvider,
    InMemoryCacheService,
    OidcJwtVerifier,
)
from modular_monolith.common.config import (
    DATABASE_POOL_SIZE,
    OUTBOX_MODULE_COUNT,
    AppSettings,
    _env_bool,
    _env_int,
    effective_outbox_workers,
    is_known_insecure_jwt_secret,
    max_worker_processes,
    parse_database_dsn,
)
from modular_monolith.common.database import ActiveUnitOfWorkScope, WakeupSignal, qualified_table, where_clause
from modular_monolith.common.domain import Error, ErrorType, Result, ValidationError, utc_now
from modular_monolith.common.event_bus import EventBusConfig, EventBusOptions, RabbitMqOptions, create_event_bus
from modular_monolith.common.event_bus.dispatcher import SubscriptionDispatcher
from modular_monolith.common.event_bus.events import IntegrationEvent, build_topic_name
from modular_monolith.common.event_bus.in_memory import InMemoryEventBus
from modular_monolith.common.event_bus.subscriptions import Subscriptions
from modular_monolith.common.kernel import AppException, PagedList, Validator, system_clock
from modular_monolith.common.metrics import (
    EVENT_BUS_DELIVERED,
    EVENT_BUS_PUBLISHED,
    HTTP_DURATION_BOUNDS,
    HTTP_SERVER_REQUEST_DURATION,
    OUTBOX_DISPATCHED,
    Metrics,
)
from modular_monolith.common.serialization import decode, encode, from_json, to_json
from modular_monolith.common.telemetry import (
    OtlpHttpExporter,
    SpanRecord,
    current_trace_context,
    current_traceparent,
    parse_traceparent,
    set_span_sink,
    trace_span,
)
from modular_monolith.common.web import (
    ExactJSONResponse,
    FixedWindowRateLimiter,
    JsonDecimal,
    RequestModel,
    exact_json_body,
)
from modular_monolith.modules.catalog.contracts import (
    ProductDiscontinuedIntegrationEvent,
    ProductPublishedIntegrationEvent,
)
from modular_monolith.modules.catalog.domain import (
    CatalogErrors,
    Category,
    Product,
    ProductDiscontinuedDomainEvent,
    ProductPriceUpdatedDomainEvent,
    ProductPublishedDomainEvent,
    ProductStatus,
)
from modular_monolith.modules.catalog.features.catalog_public_api_service import CatalogPublicApiService
from modular_monolith.modules.catalog.features.discontinue_product import ProductDiscontinuedDomainEventHandler
from modular_monolith.modules.catalog.features.publish_product import ProductPublishedDomainEventHandler
from modular_monolith.modules.catalog.features.update_product_price import ProductPriceUpdatedDomainEventHandler
from modular_monolith.modules.inventory.contracts import (
    OrderStockRejectedIntegrationEvent,
    OrderStockReservedIntegrationEvent,
)
from modular_monolith.modules.inventory.domain import (
    InventoryErrors,
    ReservationStatus,
    ReservedLineSnapshot,
    StockItem,
    StockReservation,
)
from modular_monolith.modules.inventory.features.commit_dispatched_stock import (
    ShipmentDispatchedIntegrationEventHandler as InvShipmentDispatchedHandler,
)
from modular_monolith.modules.inventory.features.demo_opening_stock import DemoOpeningStock
from modular_monolith.modules.inventory.features.mark_stock_discontinued import (
    ProductDiscontinuedIntegrationEventHandler as InvProductDiscontinuedHandler,
)
from modular_monolith.modules.inventory.features.provision_stock_item import (
    ProductPublishedIntegrationEventHandler as InvProductPublishedHandler,
)
from modular_monolith.modules.inventory.features.release_order_stock import (
    OrderCancellationAcceptedIntegrationEventHandler as InvOrderCancellationAcceptedHandler,
)
from modular_monolith.modules.inventory.features.reserve_order_stock import (
    OrderPlacedIntegrationEventHandler as InvOrderPlacedHandler,
)
from modular_monolith.modules.orders.contracts import (
    OrderCancelledIntegrationEvent,
    OrderLineItemContract,
    OrderPlacedIntegrationEvent,
)
from modular_monolith.modules.orders.domain import Customer, Order, OrderErrors, OrderLineSnapshot, OrderStatus
from modular_monolith.modules.orders.features.confirm_order_cancellation import (
    OrderCancellationAcceptedIntegrationEventHandler,
)
from modular_monolith.modules.orders.features.confirm_order_stock import OrderStockReservedIntegrationEventHandler
from modular_monolith.modules.orders.features.get_orders_overview import GetOrdersOverviewQueryHandler
from modular_monolith.modules.orders.features.mark_order_delivered import ShipmentDeliveredIntegrationEventHandler
from modular_monolith.modules.orders.features.mark_order_fulfilment_started import (
    ShipmentFulfilmentStartedIntegrationEventHandler,
)
from modular_monolith.modules.orders.features.mark_order_shipped import ShipmentDispatchedIntegrationEventHandler
from modular_monolith.modules.orders.features.place_order import OrderPlacedDomainEventHandler
from modular_monolith.modules.orders.features.reject_order_stock import OrderStockRejectedIntegrationEventHandler
from modular_monolith.modules.orders.features.update_customer_profile import UserProfileUpdatedIntegrationEventHandler
from modular_monolith.modules.orders.features.upsert_customer import UserRegisteredIntegrationEventHandler
from modular_monolith.modules.shipments.contracts import (
    OrderCancellationAcceptedIntegrationEvent,
    ShipmentDeliveredIntegrationEvent,
    ShipmentDispatchedIntegrationEvent,
    ShipmentFulfilmentStartedIntegrationEvent,
)
from modular_monolith.modules.shipments.domain import (
    OrderCancellation,
    OrderCancellationAcceptedDomainEvent,
    Shipment,
    ShipmentErrors,
    ShipmentFulfilmentStartedDomainEvent,
    ShipmentItemInput,
    ShipmentStatus,
)
from modular_monolith.modules.shipments.features.cancel_shipment_by_order import (
    OrderCancellationAcceptedDomainEventHandler,
)
from modular_monolith.modules.shipments.features.cancel_shipment_by_order import (
    OrderCancelledIntegrationEventHandler as ShipOrderCancelledHandler,
)
from modular_monolith.modules.shipments.features.create_shipment_for_order import (
    OrderStockReservedIntegrationEventHandler as ShipOrderStockReservedHandler,
)
from modular_monolith.modules.shipments.features.start_shipment_picking import (
    ShipmentFulfilmentStartedDomainEventHandler,
)
from modular_monolith.modules.users.contracts import UserProfileUpdatedIntegrationEvent, UserRegisteredIntegrationEvent
from modular_monolith.modules.users.domain import (
    Role,
    User,
    UserErrors,
    UserProfileUpdatedDomainEvent,
    UserRegisteredDomainEvent,
)
from modular_monolith.modules.users.features.register_user import UserRegisteredDomainEventHandler
from modular_monolith.modules.users.features.update_user_profile import UserProfileUpdatedDomainEventHandler


@dataclass(frozen=True)
class SampleOrderPlacedIntegrationEvent(IntegrationEvent):
    order_number: str


@dataclass(frozen=True)
class UnsubscribedCatalogUpdatedIntegrationEvent(IntegrationEvent):
    sku: str


class _FailingHandlerStub:
    def __init__(self, error: Error) -> None:
        self._error = error

    async def handle(self, *_args: Any, **_kwargs: Any) -> Result[Any]:
        return Result.failure(self._error)


class _RecordingEventBus:
    def __init__(self) -> None:
        self.events: list[IntegrationEvent] = []

    async def publish(self, integration_event: IntegrationEvent) -> None:
        self.events.append(integration_event)


class _EmptyDbExecutor:
    async def fetch_all(self, _sql: str, _params: Any = ()) -> list[dict[str, Any]]:
        return []

    async def fetch_one(self, _sql: str, _params: Any = ()) -> dict[str, Any] | None:
        return None

    async def fetch_val(self, _sql: str, _params: Any = ()) -> Any:
        return None


class CommonDomainAndApplicationTests(unittest.TestCase):
    def test_result_error_types_and_failed_value_access(self) -> None:
        err_fail = Error.failure("F.Code", "Failure desc")
        err_val = Error.validation("V.Code", "Validation desc")
        err_prob = Error.problem("P.Code", "Problem desc")
        err_nf = Error.not_found("N.Code", "NotFound desc")
        err_conf = Error.conflict("C.Code", "Conflict desc")

        self.assertEqual(ErrorType.FAILURE, err_fail.error_type)
        self.assertEqual(ErrorType.VALIDATION, err_val.error_type)
        self.assertEqual(ErrorType.PROBLEM, err_prob.error_type)
        self.assertEqual(ErrorType.NOT_FOUND, err_nf.error_type)
        self.assertEqual(ErrorType.CONFLICT, err_conf.error_type)

        ve = ValidationError.create([err_val])
        self.assertEqual("General.Validation", ve.code)
        self.assertEqual(1, len(ve.errors))

        ok = Result.success(42)
        self.assertTrue(ok.is_success)
        self.assertFalse(ok.is_failure)
        self.assertEqual(42, ok.value)

        failed: Result[int] = Result.failure(err_prob)
        self.assertTrue(failed.is_failure)
        self.assertEqual(err_prob, failed.error)
        with self.assertRaises(RuntimeError):
            _ = failed.value

        exc = AppException("TestOp", err_nf)
        self.assertEqual("TestOp", exc.operation)
        self.assertEqual(err_nf, exc.error)
        self.assertIn("N.Code", str(exc))

    def test_clock_and_paged_list_helpers(self) -> None:
        self.assertIsNotNone(system_clock().tzinfo)

        page1 = PagedList(items=[1, 2], page=1, page_size=2, total_count=5)
        self.assertTrue(page1.has_next_page)
        self.assertFalse(page1.has_previous_page)

        page3 = PagedList(items=[5], page=3, page_size=2, total_count=5)
        self.assertFalse(page3.has_next_page)
        self.assertTrue(page3.has_previous_page)

    def test_validator_covers_all_validation_rules(self) -> None:
        clean = (
            Validator()
            .not_empty("Name", "Widget")
            .max_length("Name", "Widget", 10)
            .min_length("Password", "12345678", 8)
            .exact_length("Currency", "USD", 3)
            .email("Email", "ops@example.com")
            .matches("Slug", "valid-slug", re.compile(r"^[a-z-]+$"))
            .greater_than("Price", Decimal("1.00"), Decimal("0"))
            .greater_than_or_equal("Stock", 0, 0)
            .less_than_or_equal("Qty", 10, 100)
            .not_empty_uuid("Id", uuid4())
            .not_empty_collection("Items", [1])
            .build_error()
        )
        self.assertIsNone(clean)

        invalid = (
            Validator()
            .not_empty("Name", "   ")
            .max_length("Name", "abcdefghijk", 5)
            .min_length("Password", "short", 8)
            .exact_length("Currency", "US", 3)
            .email("Email", "not-an-email")
            .matches("Slug", "INVALID SLUG!", re.compile(r"^[a-z-]+$"))
            .greater_than("Price", Decimal("0"), Decimal("0"))
            .greater_than_or_equal("Stock", -1, 0)
            .less_than_or_equal("Qty", 101, 100)
            .not_empty_uuid("Id", UUID(int=0))
            .not_empty_collection("Items", [])
            .between("Range", 0, 1, 10)
            .build_error()
        )
        self.assertIsNotNone(invalid)
        assert invalid is not None
        # "Name" fails two rules but reports only the first.
        self.assertEqual(11, len(invalid.errors))
        self.assertEqual("Name.NotEmpty", invalid.errors[0].code)
        self.assertNotIn("Name.MaxLength", [e.code for e in invalid.errors])
        self.assertEqual("Email.InvalidFormat", invalid.errors[3].code)
        self.assertEqual("Range.OutOfRange", invalid.errors[-1].code)

    def test_parse_traceparent_and_span_sink_error_recording(self) -> None:
        self.assertIsNone(parse_traceparent(None))
        self.assertIsNone(parse_traceparent("invalid"))
        self.assertIsNone(parse_traceparent("ff-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"))
        self.assertIsNone(parse_traceparent("00-00000000000000000000000000000000-00f067aa0ba902b7-01"))
        self.assertIsNone(parse_traceparent("00-4bf92f3577b34da6a3ce929d0e0e4736-0000000000000000-01"))
        self.assertIsNone(current_trace_context())
        self.assertIsNone(current_traceparent())

        recorded: list[SpanRecord] = []
        set_span_sink(recorded.append)
        try:
            with trace_span("root", kind=2, attributes={"k": "v"}) as ctx:
                self.assertEqual(ctx, current_trace_context())
                self.assertEqual(ctx.to_traceparent(), current_traceparent())

            with self.assertRaises(ValueError), trace_span("failing", kind=1):
                raise ValueError("boom")
        finally:
            set_span_sink(None)

        self.assertEqual(2, len(recorded))
        self.assertIsNone(recorded[0].status_error)
        self.assertEqual("boom", recorded[1].status_error)


class CryptoConfigAndTracingTests(unittest.TestCase):
    def test_misconfigured_authentication_cannot_disable_validation(self) -> None:
        for key, value in (
            ("Jwt__Issuer", "  "),
            ("Jwt__Audience", "  "),
            ("Authentication__Oidc__RequireHttpsMetadata", "treu"),
        ):
            env = {"ASPNETCORE_ENVIRONMENT": "Development", key: value}
            with self.subTest(key=key), patch.dict(os.environ, env, clear=True), self.assertRaises(ValueError):
                AppSettings.from_env()

    def test_argon2id_phc_matches_canonical_cross_runtime_vector_and_rejects_other_formats(self) -> None:
        hasher = Argon2idPasswordHasher()
        salt = bytes.fromhex("000102030405060708090A0B0C0D0E0F")
        encoded = hasher.hash_password("Demo!Admin123", salt=salt)
        expected_argon2 = (
            "$argon2id$v=19$m=19456,t=2,p=1$AAECAwQFBgcICQoLDA0ODw$hFDIdEJ2XZhoZoy4PXLzYUEuMaEMBvk96XyNVwczjpY"
        )
        legacy_pbkdf2 = (
            "052FA53CFC3153F254681FEAA8AD99823A64DF0C897AA211AC06E8236D1A56BF-000102030405060708090A0B0C0D0E0F"
        )
        self.assertEqual(expected_argon2, encoded)
        self.assertTrue(hasher.verify_password("Demo!Admin123", expected_argon2))
        self.assertFalse(hasher.verify_password("WrongPassword123", expected_argon2))
        self.assertFalse(hasher.verify_password("Demo!Admin123", legacy_pbkdf2))
        self.assertFalse(hasher.verify_password("Demo!Admin123", ""))
        self.assertFalse(hasher.verify_password("Demo!Admin123", "malformed-hash"))
        self.assertFalse(hasher.verify_password("Demo!Admin123", "not-hex-parts-here"))
        self.assertFalse(hasher.verify_password("Demo!Admin123", "ZZZZ-YYYY"))
        self.assertFalse(hasher.verify_password("Demo!Admin123", "$argon2id$v=18$m=19456,t=2,p=1$AAEC$AAAA"))
        self.assertFalse(hasher.verify_password("Demo!Admin123", "$argon2id$v=19$bad$AAEC$AAAA"))
        self.assertFalse(hasher.verify_password("Demo!Admin123", "$argon2id$v=19$m=bad,t=2,p=1$AAEC$AAAA"))
        self.assertFalse(hasher.verify_password("Demo!Admin123", "$argon2id$v=19$m=4,t=2,p=1$AAEC$AAAA"))
        self.assertFalse(hasher.verify_password("Demo!Admin123", "$argon2id$v=19$m=19456,t=2,p=1$***$***"))

        random_hash = hasher.hash_password("Demo!Random123")
        self.assertTrue(random_hash.startswith("$argon2id$v=19$m=19456,t=2,p=1$"))
        self.assertTrue(hasher.verify_password("Demo!Random123", random_hash))

    def test_hs512_jwt_and_oidc_jwks_roundtrip_and_failure_cases(self) -> None:
        import http.server
        import threading

        import jwt as pyjwt
        from cryptography.hazmat.primitives.asymmetric import ec

        secret = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef-unit"
        provider = Hs512JwtProvider(
            issuer="modular-monolith-api",
            audience="modular-monolith-web",
            secret_key=secret,
            expiration_minutes=60,
        )
        uid = uuid4()
        token = provider.create_token(uid, str(uid), "admin@example.com", ["Admin"])
        claims = provider.verify_token(token)
        self.assertIsNotNone(claims)
        assert claims is not None
        self.assertEqual(str(uid), claims["sub"])
        self.assertEqual("admin@example.com", claims["email"])
        self.assertEqual("modular-monolith-api", claims["iss"])
        self.assertEqual("modular-monolith-web", claims["aud"])

        # Wrong secret
        wrong_provider = Hs512JwtProvider(
            issuer="modular-monolith-api",
            audience="modular-monolith-web",
            secret_key="different-secret-hs512-jwt-signing-key-0000000000000000000000000000!",
        )
        self.assertIsNone(wrong_provider.verify_token(token))

        # Malformed & wrong algorithm (HS256 rejected)
        self.assertIsNone(provider.verify_token("only.two"))
        self.assertIsNone(provider.verify_token("!!!.@@@.###"))
        future = int(time.time()) + 3600
        tok_hs256 = pyjwt.encode(
            {"sub": str(uid), "iss": "modular-monolith-api", "aud": "modular-monolith-web", "exp": future},
            secret,
            algorithm="HS256",
        )
        self.assertIsNone(provider.verify_token(tok_hs256))

        # Issuer, audience, expiration, and missing-exp checks
        self.assertIsNone(
            provider.verify_token(
                pyjwt.encode(
                    {"sub": str(uid), "iss": "other", "aud": "modular-monolith-web", "exp": future},
                    secret,
                    algorithm="HS512",
                )
            )
        )
        self.assertIsNone(
            provider.verify_token(
                pyjwt.encode(
                    {"sub": str(uid), "iss": "modular-monolith-api", "aud": "other", "exp": future},
                    secret,
                    algorithm="HS512",
                )
            )
        )
        self.assertIsNotNone(
            provider.verify_token(
                pyjwt.encode(
                    {
                        "sub": str(uid),
                        "iss": "modular-monolith-api",
                        "aud": ["modular-monolith-web", "other"],
                        "exp": future,
                    },
                    secret,
                    algorithm="HS512",
                )
            )
        )
        self.assertIsNone(
            provider.verify_token(
                pyjwt.encode(
                    {
                        "sub": str(uid),
                        "iss": "modular-monolith-api",
                        "aud": "modular-monolith-web",
                        "exp": int(time.time()) - 100,
                    },
                    secret,
                    algorithm="HS512",
                )
            )
        )
        self.assertIsNone(
            provider.verify_token(
                pyjwt.encode(
                    {"sub": str(uid), "iss": "modular-monolith-api", "aud": "modular-monolith-web"},
                    secret,
                    algorithm="HS512",
                )
            )
        )

        # Real OIDC Discovery + ECDSA ES256 JWKS verification
        priv_key = ec.generate_private_key(ec.SECP256R1())
        pub_numbers = priv_key.public_key().public_numbers()
        kid = "modular-monolith-py-es256-1"
        jwk_doc = {
            "keys": [
                {
                    "kty": "EC",
                    "crv": "P-256",
                    "use": "sig",
                    "alg": "ES256",
                    "kid": kid,
                    "x": base64.urlsafe_b64encode(pub_numbers.x.to_bytes(32, "big")).rstrip(b"=").decode(),
                    "y": base64.urlsafe_b64encode(pub_numbers.y.to_bytes(32, "big")).rstrip(b"=").decode(),
                }
            ]
        }

        class _MockOidcHandler(http.server.BaseHTTPRequestHandler):
            def do_GET(self) -> None:
                base_url = f"http://127.0.0.1:{self.server.server_address[1]}"
                if self.path == "/.well-known/openid-configuration":
                    body = json.dumps({"issuer": base_url, "jwks_uri": f"{base_url}/jwks"}).encode()
                elif self.path == "/jwks":
                    body = json.dumps(jwk_doc).encode()
                else:
                    self.send_response(404)
                    self.end_headers()
                    return
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, format: str, *args: Any) -> None:
                return

        srv = http.server.HTTPServer(("127.0.0.1", 0), _MockOidcHandler)
        thread = threading.Thread(target=srv.serve_forever, daemon=True)
        thread.start()
        try:
            authority = f"http://127.0.0.1:{srv.server_address[1]}"
            strict_verifier = OidcJwtVerifier(
                authority=authority, audience="modular-monolith-web", require_https_metadata=True
            )
            oidc_tok = pyjwt.encode(
                {"sub": "ext-1", "iss": authority, "aud": "modular-monolith-web", "exp": future},
                priv_key,
                algorithm="ES256",
                headers={"kid": kid},
            )
            with self.assertLogs("modular_monolith.auth", "WARNING"):
                self.assertIsNone(strict_verifier.verify_token(oidc_tok))

            verifier = OidcJwtVerifier(
                authority=authority, audience="modular-monolith-web", require_https_metadata=False
            )
            verified = verifier.verify_token(oidc_tok)
            self.assertIsNotNone(verified)
            assert verified is not None
            self.assertEqual("ext-1", verified["sub"])
            # Symmetric HS512 token MUST be rejected in OIDC mode
            self.assertIsNone(verifier.verify_token(token))
        finally:
            srv.shutdown()
            srv.server_close()

    def test_parse_helpers_dsn_and_settings_from_env(self) -> None:
        for raw, flag, number in ((None, True, 42), ("   ", True, 42), ("NO", False, None), ("1", True, 1)):
            with self.subTest(raw=raw), patch.dict(os.environ, {} if raw is None else {"Setting": raw}, clear=True):
                self.assertEqual(flag, _env_bool(True, "Setting"))
                if number is not None:
                    self.assertEqual(number, _env_int(42, "Setting"))
        with patch.dict(os.environ, {"Setting": "30d"}, clear=True):
            for read in (lambda: _env_bool(True, "Setting"), lambda: _env_int(42, "Setting")):
                with self.assertRaisesRegex(ValueError, "Setting must be"):
                    read()
        with self.assertRaisesRegex(ValueError, "SSL Mode"):
            parse_database_dsn(None, "Host=pg;SSL Mode=Strict")

        url = "postgres://modular_monolith:pw@db:5432/modular_monolith"
        self.assertEqual(url, parse_database_dsn(url, "Host=ignored;Database=ignored"))
        self.assertEqual(url, parse_database_dsn(None, url))

        ado = (
            "Host=postgres;Port=5432;Database=modular_monolith_db;Username=modular_monolith_u;"
            "Password=sec'ret\\x;SSL Mode=VerifyCA;IgnoredNoEquals;Include Error Detail=true"
        )
        dsn = parse_database_dsn(None, ado)
        self.assertIn("host='postgres'", dsn)
        self.assertIn("port='5432'", dsn)
        self.assertIn("dbname='modular_monolith_db'", dsn)
        self.assertIn("user='modular_monolith_u'", dsn)
        self.assertIn("sslmode='verify-ca'", dsn)
        self.assertNotIn("Include Error Detail", dsn)

        ado_full = "Server=pg;Initial Catalog=db;User ID=u;Pwd=p;SslMode=VerifyFull"
        self.assertIn("sslmode='verify-full'", parse_database_dsn(None, ado_full))
        self.assertEqual(
            "postgresql://modular_monolith:modular_monolith_dev_password@localhost:5432/modular_monolith",
            parse_database_dsn(None, None),
        )

        custom_env = {
            "PORT": "http://+:9095",
            "DATABASE_URL": "postgresql://u:p@h:5432/db",
            "Database__ApplyMigrationsOnStartup": "false",
            "Database__SeedDemoData": "false",
            "Authentication__Mode": "LocalJwt",
            "Jwt__SecretKey": "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef-prod",
            "Cors__AllowedOrigins__0": "https://app.example.com",
            "OTEL_EXPORTER_OTLP_ENDPOINT": "http://otel:4318",
            "OTEL_EXPORTER_OTLP_PROTOCOL": "http/protobuf",
            "Server__Workers": "6",
        }
        with patch.dict(os.environ, custom_env, clear=True):
            cfg = AppSettings.from_env()
            self.assertEqual(9095, cfg.port)
            self.assertEqual(6, cfg.workers)
            self.assertEqual(10, cfg.pool_size_per_worker)
            self.assertFalse(cfg.access_log)
            self.assertFalse(cfg.apply_migrations_on_startup)
            self.assertFalse(cfg.seed_demo_data)
            self.assertFalse(cfg.is_oidc_mode)
            self.assertEqual(["https://app.example.com"], cfg.cors_allowed_origins)
            self.assertEqual("http://otel:4318", cfg.otlp_http_endpoint)

        with patch.dict(os.environ, {}, clear=True), self.assertRaises(ValueError):
            AppSettings.from_env()

        with (
            patch.dict(
                os.environ,
                {"Jwt__SecretKey": "modular-monolith-local-development-jwt-signing-key-do-not-use-in-production-64b!"},
                clear=True,
            ),
            self.assertRaises(ValueError),
        ):
            AppSettings.from_env()

        self.assertTrue(is_known_insecure_jwt_secret("replace-with-key"))

        with patch.dict(os.environ, {"ASPNETCORE_ENVIRONMENT": "Development"}, clear=True):
            dev_cfg = AppSettings.from_env()
            self.assertGreaterEqual(len(dev_cfg.jwt_secret_key), 64)
            self.assertEqual(1, dev_cfg.workers)
            self.assertEqual(64, dev_cfg.pool_size_per_worker)

        from modular_monolith.api import main as api_main
        from modular_monolith.api import server as api_server

        dev_env = {"ASPNETCORE_ENVIRONMENT": "Development"}
        with (
            patch.dict(os.environ, {**dev_env, "Server__Workers": "4"}, clear=True),
            patch("uvicorn.run") as uvicorn_run,
        ):
            api_server.run()
            self.assertEqual("modular_monolith.api.main:create_app", uvicorn_run.call_args.args[0])
            self.assertEqual(4, uvicorn_run.call_args.kwargs["workers"])
            self.assertTrue(uvicorn_run.call_args.kwargs["factory"])
            self.assertFalse(uvicorn_run.call_args.kwargs["access_log"])
        with (
            patch.dict(os.environ, {**dev_env, "Server__AccessLog": "true"}, clear=True),
            patch("uvicorn.run") as uvicorn_run,
            patch.object(api_main, "create_app", return_value="app") as create_app,
        ):
            api_server.run()
            create_app.assert_called_once()
            self.assertEqual("app", uvicorn_run.call_args.args[0])
            self.assertTrue(uvicorn_run.call_args.kwargs["access_log"])

        with patch.dict(os.environ, {"Jwt__SecretKey": "too-short"}, clear=True), self.assertRaises(ValueError):
            AppSettings.from_env()

        with patch.dict(os.environ, {"Authentication__Mode": "Oidc"}, clear=True), self.assertRaises(ValueError):
            AppSettings.from_env()

        with patch.dict(
            os.environ,
            {
                "Authentication__Mode": "Oidc",
                "Authentication__Oidc__Authority": "https://idp.example.com",
                "Authentication__Oidc__Audience": "modular-monolith-api",
                "Jwt__SecretKey": "short",
            },
            clear=True,
        ):
            oidc_cfg = AppSettings.from_env()
            self.assertTrue(oidc_cfg.is_oidc_mode)
            self.assertTrue(oidc_cfg.oidc_require_https_metadata)

    def test_settings_that_cannot_work_are_refused_at_startup(self) -> None:
        dev = {"ASPNETCORE_ENVIRONMENT": "Development"}
        oidc = {**dev, "Authentication__Mode": "Oidc", "Authentication__Oidc__Authority": "https://idp.example.com"}
        for env, message in (
            ({**dev, "Authentication__Mode": "Saml"}, "Authentication__Mode must be LocalJwt or Oidc"),
            ({**dev, "Authentication__Mode": "Oidc"}, "Authentication__Oidc__Authority must be configured"),
            (oidc, "Authentication__Oidc__Audience must be configured"),
            ({**dev, "EventBus__Transport": "Kafka"}, "EventBus__Transport must be InMemory or RabbitMq"),
        ):
            with (
                self.subTest(message),
                patch.dict(os.environ, env, clear=True),
                self.assertRaisesRegex(ValueError, message),
            ):
                AppSettings.from_env()

    def test_w3c_traceparent_context_propagation(self) -> None:
        incoming = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"
        with trace_span("HTTP POST /api/orders", kind=2, parent_traceparent=incoming) as server_ctx:
            self.assertEqual("4bf92f3577b34da6a3ce929d0e0e4736", server_ctx.trace_id)
            self.assertNotEqual("00f067aa0ba902b7", server_ctx.span_id)
            with trace_span("publish order-placed", kind=4) as child_ctx:
                self.assertEqual(server_ctx.trace_id, child_ctx.trace_id)


class FirstAdministratorSettingsTests(unittest.TestCase):
    _DEV = {"ASPNETCORE_ENVIRONMENT": "Development"}

    def _settings(self, **env: str) -> AppSettings:
        with patch.dict(os.environ, {**self._DEV, **env}, clear=True):
            return AppSettings.from_env()

    def test_local_jwt_needs_both_email_and_password_and_does_not_trim_the_password(self) -> None:
        for alone in (
            {"FirstAdmin__Email": " owner@example.com ", "FirstAdmin__Password": ""},
            {"FirstAdmin__Email": " ", "FIRST_ADMIN_PASSWORD": "Owner!Passw0rd"},
        ):
            with self.subTest(alone), self.assertRaisesRegex(ValueError, "must be configured together"):
                self._settings(**alone)

        cfg = self._settings(FirstAdmin__Email=" owner@example.com ", FirstAdmin__Password=" spaced password ")
        self.assertEqual(("owner@example.com", " spaced password "), (cfg.first_admin_email, cfg.first_admin_password))
        self.assertNotIn("spaced password", repr(cfg))

    def test_empty_values_are_unset_and_the_aliases_are_read(self) -> None:
        # docker compose passes an empty string for a variable the operator did not set.
        cfg = self._settings(FirstAdmin__Email="", FirstAdmin__Password="", FirstAdmin__OidcSubject="")
        self.assertIsNone(cfg.first_admin_email)
        self.assertIsNone(cfg.first_admin_password)
        self.assertIsNone(cfg.first_admin_oidc_subject)

        cfg = self._settings(
            FirstAdmin__Email="",
            FIRST_ADMIN_EMAIL="owner@example.com",
            FIRST_ADMIN_PASSWORD="Owner!Passw0rd",
            FIRST_ADMIN_OIDC_SUBJECT="auth0|owner",
        )
        self.assertEqual("owner@example.com", cfg.first_admin_email)
        self.assertEqual("Owner!Passw0rd", cfg.first_admin_password)
        self.assertEqual("auth0|owner", cfg.first_admin_oidc_subject)


class ParallelSagaSettingsTests(unittest.TestCase):
    _DEV = {"ASPNETCORE_ENVIRONMENT": "Development"}

    def test_outbox_pool_guard_keeps_claimed_batches_to_half_the_pool_and_one_worker_per_module(self) -> None:
        # (configured, pool limit of this process, modules with an outbox) -> workers per module
        cases = {
            (4, 64, 5): 4,  # the default on the benchmark's 64 connections
            (8, 64, 5): 6,
            (6, 64, 5): 6,
            (4, 10, 5): 1,  # one of six worker processes
            (4, 20, 5): 2,
            (4, 29, 5): 2,
            (4, 1, 5): 1,
            (1, 64, 5): 1,
            (0, 64, 5): 1,
            (-3, 64, 5): 1,
            (100, 64, 1): 32,
        }
        for (configured, pool_max, modules), expected in cases.items():
            with self.subTest(configured=configured, pool_max=pool_max, modules=modules):
                workers = effective_outbox_workers(configured, pool_max, modules)
                self.assertEqual(expected, workers)
                self.assertGreaterEqual(workers, 1)
                if pool_max >= 2 * modules:
                    # The claimed batches of all modules together hold at most half the pool.
                    self.assertLessEqual(workers * modules, pool_max // 2)
                else:
                    # A pool this small cannot keep that promise; startup refuses it (see the test below).
                    self.assertGreater(workers * modules, pool_max // 2)

    def test_startup_refuses_worker_processes_with_under_two_connections_per_module(self) -> None:
        self.assertEqual(6, max_worker_processes(pool_size=64, module_count=5))
        most = max_worker_processes()
        with patch.dict(os.environ, {**self._DEV, "Server__Workers": str(most)}, clear=True):
            self.assertEqual(DATABASE_POOL_SIZE // most, AppSettings.from_env().pool_size_per_worker)
        with (
            patch.dict(os.environ, {**self._DEV, "Server__Workers": str(most + 1)}, clear=True),
            self.assertRaisesRegex(ValueError, f"Server__Workers={most + 1} .* at most {most} worker processes"),
        ):
            AppSettings.from_env()

    def test_settings_default_to_four_and_treat_values_below_one_as_one(self) -> None:
        with patch.dict(os.environ, self._DEV, clear=True):
            cfg = AppSettings.from_env()
        self.assertEqual((4, 4), (cfg.outbox_workers, cfg.event_bus_consumer_concurrency))

        with patch.dict(
            os.environ, {**self._DEV, "Outbox__Workers": "8", "EventBus__ConsumerConcurrency": "2"}, clear=True
        ):
            cfg = AppSettings.from_env()
        self.assertEqual((8, 2), (cfg.outbox_workers, cfg.event_bus_consumer_concurrency))

        with patch.dict(
            os.environ, {**self._DEV, "Outbox__Workers": "0", "EventBus__ConsumerConcurrency": "-5"}, clear=True
        ):
            cfg = AppSettings.from_env()
        self.assertEqual((1, 1), (cfg.outbox_workers, cfg.event_bus_consumer_concurrency))

    def test_the_guard_uses_the_pool_of_one_worker_process_and_startup_logs_a_limited_number(self) -> None:
        from modular_monolith.api import main as api_main
        from modular_monolith.api import server as api_server

        def _start(env: dict[str, str]) -> int:
            """Runs the entry point without serving and returns the workers the modules are built with."""
            with (
                patch.dict(os.environ, {**self._DEV, **env}, clear=True),
                patch("uvicorn.run"),
                patch.object(api_main, "create_app"),
            ):
                api_server.run()
                return AppSettings.from_env().outbox_workers_per_module

        # A single process owns all 64 connections and gets the configured 4 without a log line.
        with self.assertNoLogs("modular_monolith.outbox", level="INFO"):
            self.assertEqual(4, _start({}))
        # The most worker processes allowed leaves each of them room for one worker per module.
        with self.assertLogs("modular_monolith.outbox", level="INFO") as logs:
            self.assertEqual(1, _start({"Server__Workers": str(max_worker_processes())}))
        self.assertEqual(1, len(logs.output))
        self.assertIn("Outbox__Workers=4 is limited to 1 per module", logs.output[0])
        with self.assertLogs("modular_monolith.outbox", level="INFO") as logs:
            limit = _start({"Outbox__Workers": "100"})
        self.assertEqual(DATABASE_POOL_SIZE // (2 * OUTBOX_MODULE_COUNT), limit)
        self.assertIn(f"Outbox__Workers=100 is limited to {limit} per module", logs.output[0])

    def test_modules_are_built_with_the_guarded_number_of_workers(self) -> None:
        from modular_monolith.api.main import create_app
        from modular_monolith.common.outbox import OutboxOptions

        class _StopBuilding(Exception):
            pass

        with patch.dict(os.environ, {**self._DEV, "Server__Workers": "2", "Outbox__Workers": "100"}, clear=True):
            cfg = AppSettings.from_env()
        guarded = effective_outbox_workers(100, DATABASE_POOL_SIZE // 2, OUTBOX_MODULE_COUNT)
        self.assertEqual(guarded, cfg.outbox_workers_per_module)
        with (
            patch("modular_monolith.api.main.build_users_module", side_effect=_StopBuilding) as build_users,
            self.assertRaises(_StopBuilding),
        ):
            create_app(cfg)
        outbox_options = next(arg for arg in build_users.call_args.args if isinstance(arg, OutboxOptions))
        self.assertEqual(guarded, outbox_options.workers)


class _EchoBody(RequestModel):
    text: str = ""


class RequestBodyLimitTests(unittest.TestCase):
    def test_bodies_over_the_limit_are_refused_with_413_whether_declared_or_streamed(self) -> None:
        from fastapi import FastAPI
        from fastapi.testclient import TestClient

        from modular_monolith.common.web import RequestBodyLimitMiddleware, register_exception_handlers

        app = FastAPI()
        register_exception_handlers(app)
        app.add_middleware(RequestBodyLimitMiddleware, max_bytes=64)

        @app.post("/echo")
        async def _echo(body: _EchoBody) -> dict[str, int]:
            return {"length": len(body.text)}

        with TestClient(app) as client:  # the lifespan scope passes straight through
            self.assertEqual({"length": 10}, client.post("/echo", json={"text": "x" * 10}).json())
            declared = client.post("/echo", json={"text": "x" * 100})
            streamed = client.post(
                "/echo",
                content=iter([b'{"text": "', b"x" * 100, b'"}']),
                headers={"content-type": "application/json"},
            )
        self.assertNotIn("content-length", {k.lower() for k in streamed.request.headers})
        for response in (declared, streamed):
            self.assertEqual(413, response.status_code)
            self.assertEqual("Request.TooLarge", response.json()["title"])

    def test_the_application_installs_the_limit_of_one_megabyte(self) -> None:
        from modular_monolith.api.main import create_app
        from modular_monolith.common.web import MAX_REQUEST_BODY_BYTES, RequestBodyLimitMiddleware

        with patch.dict(os.environ, {"ASPNETCORE_ENVIRONMENT": "Development"}, clear=True):
            app = create_app(AppSettings.from_env())
        self.assertIn(RequestBodyLimitMiddleware, [m.cls for m in app.user_middleware])
        self.assertEqual(1024 * 1024, MAX_REQUEST_BODY_BYTES)


class InputBoundsTests(unittest.IsolatedAsyncioTestCase):
    """Values a column cannot hold are validation errors (400), never a database error (500)."""

    @staticmethod
    def _codes(res: Result[Any]) -> list[str]:
        assert isinstance(res.error, ValidationError)
        return [e.code for e in res.error.errors]

    async def test_catalog_prices_and_weights_are_bounded_by_their_columns(self) -> None:
        from modular_monolith.modules.catalog.features.create_product import (
            CreateProductCommand,
            CreateProductCommandHandler,
        )
        from modular_monolith.modules.catalog.features.update_product_details import (
            UpdateProductDetailsCommand,
            UpdateProductDetailsCommandHandler,
        )
        from modular_monolith.modules.catalog.features.update_product_price import (
            UpdateProductPriceCommand,
            UpdateProductPriceCommandHandler,
        )

        price = UpdateProductPriceCommandHandler(system_clock, None)  # type: ignore[arg-type]
        for value, code in (
            (Decimal("1e30"), "UnitPrice.LessThanOrEqual"),
            (Decimal("0.004"), "UnitPrice.GreaterThan"),
            (Decimal("0"), "UnitPrice.GreaterThan"),
        ):
            with self.subTest(value=value):
                self.assertEqual([code], self._codes(await price.handle(UpdateProductPriceCommand(uuid4(), value))))

        create = CreateProductCommandHandler(system_clock, None)  # type: ignore[arg-type]
        res = await create.handle(
            CreateProductCommand(uuid4(), "SKU-1", "Name", "", Decimal("0.005"), "USD", 2**31, False)
        )
        self.assertEqual(["UnitPrice.GreaterThan", "WeightGrams.LessThanOrEqual"], self._codes(res))

        details = UpdateProductDetailsCommandHandler(system_clock, None)  # type: ignore[arg-type]
        res = await details.handle(UpdateProductDetailsCommand(uuid4(), "Name", "", 2**31))
        self.assertEqual(["WeightGrams.LessThanOrEqual"], self._codes(res))

    async def test_stock_quantities_are_bounded_by_their_columns(self) -> None:
        from modular_monolith.modules.inventory.features.adjust_stock import (
            AdjustStockCommand,
            AdjustStockCommandHandler,
        )
        from modular_monolith.modules.inventory.features.restock_item import (
            RestockItemCommand,
            RestockItemCommandHandler,
        )

        restock = RestockItemCommandHandler(system_clock, None)  # type: ignore[arg-type]
        res = await restock.handle(RestockItemCommand(uuid4(), 2**31, "PO-1"))
        self.assertEqual(["Quantity.LessThanOrEqual"], self._codes(res))

        adjust = AdjustStockCommandHandler(system_clock, None)  # type: ignore[arg-type]
        res = await adjust.handle(AdjustStockCommand(uuid4(), -(2**31), 2**31, "Count"))
        self.assertEqual(["QuantityDelta.OutOfRange", "ReorderThreshold.LessThanOrEqual"], self._codes(res))

        item = StockItem.provision(uuid4(), "SKU", "Name", 2_147_483_000, 0, utc_now())[0]
        self.assertEqual(InventoryErrors.STOCK_CAPACITY_EXCEEDED, item.restock(1_000, "PO-2", utc_now()).error)
        self.assertEqual(InventoryErrors.STOCK_CAPACITY_EXCEEDED, item.adjust(1_000, None, "Count", utc_now()).error)
        self.assertTrue(item.restock(647, "PO-3", utc_now()).is_success)
        self.assertEqual(2_147_483_647, item.quantity_on_hand)

    def test_a_price_that_rounds_to_zero_cents_is_not_positive(self) -> None:
        self.assertEqual(
            CatalogErrors.NON_POSITIVE_PRICE,
            Product.create_draft(uuid4(), "SKU", "Name", "", Decimal("0.004"), "USD", 1, utc_now()).error,
        )
        product = Product.create_draft(uuid4(), "SKU", "Name", "", Decimal("0.006"), "USD", 1, utc_now()).value
        self.assertEqual(Decimal("0.01"), product.unit_price)
        self.assertEqual(CatalogErrors.NON_POSITIVE_PRICE, product.update_price(Decimal("0.005"), utc_now()).error)

    async def test_an_order_has_at_most_one_hundred_lines(self) -> None:
        from modular_monolith.modules.orders.features.place_order import (
            MAX_ORDER_LINES,
            PlaceOrderCommand,
            PlaceOrderCommandHandler,
            PlaceOrderLineRequest,
        )

        self.assertEqual(100, MAX_ORDER_LINES)
        lines = tuple(PlaceOrderLineRequest(uuid4(), 1) for _ in range(MAX_ORDER_LINES - 1))
        lines += (PlaceOrderLineRequest(UUID(int=0), 0), PlaceOrderLineRequest(uuid4(), 1))
        handler = PlaceOrderCommandHandler(None, system_clock, None)  # type: ignore[arg-type]
        res = await handler.handle(PlaceOrderCommand(uuid4(), None, None, "Street", "City", "RS", "11000", lines))
        self.assertEqual(["Items.MaxLength"], self._codes(res))
        at_limit = await handler.handle(
            PlaceOrderCommand(uuid4(), None, None, "Street", "City", "RS", "11000", lines[:MAX_ORDER_LINES])
        )
        self.assertEqual(["Items[99].ProductId.NotEmpty", "Items[99].Quantity.GreaterThan"], self._codes(at_limit))
        self.assertIsNone(Validator().max_items("Items", lines[:MAX_ORDER_LINES], MAX_ORDER_LINES).build_error())

    def test_page_numbers_past_any_table_are_clamped_so_the_offset_fits(self) -> None:
        from modular_monolith.common.kernel import INT32_MAX, MAX_PAGE, normalize_paging

        page, size, offset = normalize_paging(10**30, 100)
        self.assertEqual((MAX_PAGE, 100), (page, size))
        self.assertLessEqual(offset, INT32_MAX)

    def test_a_long_stock_rejection_is_summarized_to_fit_its_column(self) -> None:
        from modular_monolith.modules.inventory.features.reserve_order_stock import (
            MAX_REJECTION_REASON_LENGTH,
            summarize_shortages,
        )

        shortages = [f"SKU 'SKU-{i:08d}' requested 5 but only 1 available." for i in range(100)]
        self.assertEqual("A. B.", summarize_shortages(["A.", "B."]))
        reason = summarize_shortages(shortages)
        self.assertLessEqual(len(reason), MAX_REJECTION_REASON_LENGTH)
        self.assertTrue(reason.startswith(shortages[0]))
        kept = sum(1 for s in shortages if s in reason)
        self.assertTrue(reason.endswith(f" {len(shortages) - kept} more lines cannot be reserved."))
        self.assertEqual("1 more line cannot be reserved.", summarize_shortages(["x" * 2000]))


class OidcLastKnownGoodTests(unittest.TestCase):
    def test_a_failed_refresh_keeps_serving_the_last_discovery_document_and_key_set(self) -> None:
        import http.server
        import threading

        import jwt as pyjwt
        from cryptography.hazmat.primitives.asymmetric import ec

        priv_key = ec.generate_private_key(ec.SECP256R1())
        numbers = priv_key.public_key().public_numbers()
        jwk = {
            "kty": "EC",
            "crv": "P-256",
            "use": "sig",
            "alg": "ES256",
            "kid": "k1",
            "x": base64.urlsafe_b64encode(numbers.x.to_bytes(32, "big")).rstrip(b"=").decode(),
            "y": base64.urlsafe_b64encode(numbers.y.to_bytes(32, "big")).rstrip(b"=").decode(),
        }
        up = {"discovery": True, "jwks": True}
        fetches: list[str] = []

        class _Idp(http.server.BaseHTTPRequestHandler):
            def do_GET(self) -> None:
                base_url = f"http://127.0.0.1:{self.server.server_address[1]}"
                fetches.append(self.path)
                if self.path == "/.well-known/openid-configuration" and up["discovery"]:
                    body = json.dumps({"issuer": base_url, "jwks_uri": f"{base_url}/jwks"}).encode()
                elif self.path == "/jwks" and up["jwks"]:
                    body = json.dumps({"keys": [jwk]}).encode()
                else:
                    self.send_response(503)
                    self.end_headers()
                    return
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, format: str, *args: Any) -> None:
                return

        srv = http.server.HTTPServer(("127.0.0.1", 0), _Idp)
        threading.Thread(target=srv.serve_forever, daemon=True).start()
        self.addCleanup(srv.server_close)
        self.addCleanup(srv.shutdown)
        authority = f"http://127.0.0.1:{srv.server_address[1]}"
        future = int(time.time()) + 3600

        def _token(kid: str = "k1", exp: int = future) -> str:
            claims = {"sub": "ext-1", "iss": authority, "aud": "web", "exp": exp}
            return pyjwt.encode(claims, priv_key, algorithm="ES256", headers={"kid": kid})

        # With nothing fetched yet, an unreachable JWKS endpoint fails the token.
        up["jwks"] = False
        cold = OidcJwtVerifier(authority=authority, audience="web", require_https_metadata=False)
        with self.assertLogs("modular_monolith.auth", "WARNING") as logs:
            self.assertIsNone(cold.verify_token(_token()))
        self.assertIn("JWKS endpoint is unreachable (PyJWKClientConnectionError)", logs.output[0])
        up["jwks"] = True

        verifier = OidcJwtVerifier(authority=authority, audience="web", require_https_metadata=False)
        self.assertIsNotNone(verifier.verify_token(_token()))
        client = verifier._jwks_client
        assert client is not None and client.jwk_set_cache is not None

        # The identity provider goes down and both caches expire: the last document and key set still verify.
        up.update(discovery=False, jwks=False)
        verifier._discovery_expires_at = 0.0
        client.jwk_set_cache.lifespan = 0.000001
        with self.assertLogs("modular_monolith.auth", "WARNING") as logs:
            self.assertIsNotNone(verifier.verify_token(_token()))
        self.assertIn("discovery refresh failed (HTTPError)", logs.output[0])
        self.assertIn("JWKS refresh failed (PyJWKClientConnectionError)", logs.output[1])
        client.jwk_set_cache.lifespan = 300.0

        # A failed refresh is retried after a pause, not on every request.
        fetches.clear()
        self.assertIsNotNone(verifier.verify_token(_token()))
        self.assertEqual([], fetches)

        # While another thread refreshes, an expired document is served without waiting for it.
        verifier._discovery_expires_at = 0.0
        with verifier._refresh_lock:
            self.assertIsNotNone(verifier.verify_token(_token()))
        self.assertEqual([], fetches)

        # A refresh that finds the document already fresh fetches nothing.
        verifier._discovery_expires_at = time.monotonic() + 300
        self.assertEqual((authority, client), verifier._refresh_discovery())
        self.assertEqual([], fetches)

        # Back up: the same jwks_uri keeps its key client and cache.
        up.update(discovery=True, jwks=True)
        verifier._discovery_expires_at = 0.0
        self.assertIsNotNone(verifier.verify_token(_token()))
        self.assertIs(client, verifier._jwks_client)
        self.assertEqual(["/.well-known/openid-configuration"], fetches)

        # A bad token is logged at INFO with its class only.
        with self.assertLogs("modular_monolith.auth", "INFO") as logs:
            self.assertIsNone(verifier.verify_token(_token(exp=int(time.time()) - 3600)))
            self.assertIsNone(verifier.verify_token(_token(kid="unknown")))
        self.assertEqual(
            ["OIDC token rejected (ExpiredSignatureError).", "OIDC token rejected (PyJWKClientError)."],
            [record.getMessage() for record in logs.records],
        )


class OidcDiscoveryRefusalTests(unittest.TestCase):
    """A discovery document that is incomplete, or that would fetch keys over plain HTTP, verifies no token."""

    def _discover(self, document: dict[str, str] | None = None, authority: str = "https://idp.test", **kw: Any) -> Any:
        response = io.BytesIO(json.dumps(document or {}).encode())
        with patch("urllib.request.urlopen", return_value=response) as urlopen:
            try:
                return OidcJwtVerifier(authority=authority, audience="web", **kw)._fetch_discovery()
            finally:
                self.requested = [call.args[0] for call in urlopen.call_args_list]

    def test_plain_http_is_refused_at_every_step_unless_it_is_allowed(self) -> None:
        plain = {"issuer": "http://idp.test", "jwks_uri": "http://idp.test/jwks"}
        with self.assertRaisesRegex(ValueError, "authority must use HTTPS"):
            self._discover(plain, authority="http://idp.test")
        with self.assertRaisesRegex(ValueError, "metadata URL must use HTTPS"):
            self._discover(plain, metadata_address="http://idp.test/metadata")
        self.assertEqual([], self.requested)
        with self.assertRaisesRegex(ValueError, "jwks_uri must use HTTPS"):
            self._discover(plain)
        self.assertEqual(
            ("http://idp.test", "http://idp.test/jwks"),
            self._discover(plain, authority="http://idp.test", require_https_metadata=False),
        )

    def test_a_document_without_issuer_or_keys_is_refused(self) -> None:
        for document in ({"issuer": "https://idp.test"}, {"jwks_uri": "https://idp.test/jwks"}):
            with self.subTest(document), self.assertRaisesRegex(ValueError, "missing issuer or jwks_uri"):
                self._discover(document)


class InfraAsyncPrimitivesTests(unittest.IsolatedAsyncioTestCase):
    async def test_wakeup_signal_wakes_one_idle_waiter_per_pulse_and_keeps_one_pulse(self) -> None:
        signal = WakeupSignal()
        # With nobody waiting, pulses collapse into one that the next waiter takes without waiting.
        signal.pulse()
        signal.pulse()
        self.assertTrue(await signal.wait(0))
        self.assertFalse(await signal.wait(0))

        woken: list[str] = []

        async def _worker(name: str) -> None:
            await signal.wait()
            woken.append(name)

        first, second = asyncio.create_task(_worker("first")), asyncio.create_task(_worker("second"))
        await asyncio.sleep(0)  # both run up to their wait
        signal.pulse()
        await asyncio.wait_for(first, 5)
        self.assertEqual(["first"], woken)
        self.assertFalse(second.done())
        self.assertTrue(signal.wake_idle())
        await asyncio.wait_for(second, 5)
        self.assertEqual(["first", "second"], woken)
        # Waking an idle waiter keeps nothing when nobody is idle, unlike a pulse.
        self.assertFalse(signal.wake_idle())
        self.assertFalse(await signal.wait(0))

        # A waiter that timed out or was cancelled is no longer idle: the next pulse is kept instead.
        self.assertFalse(await signal.wait(0.001))
        cancelled = asyncio.create_task(signal.wait())
        await asyncio.sleep(0)
        cancelled.cancel()
        await asyncio.gather(cancelled, return_exceptions=True)
        signal.pulse()
        self.assertTrue(await signal.wait(0))

    async def test_a_role_change_during_a_query_cannot_restore_stale_grants(self) -> None:
        from unittest.mock import AsyncMock

        from modular_monolith.common.auth import ExternalIdentityInfo, PermissionsResponse
        from modular_monolith.modules.users.features.permission_service import UsersPermissionService

        cache = InMemoryCacheService()
        user_id = uuid4()
        query = AsyncMock()
        service = UsersPermissionService(query, AsyncMock(), cache, AsyncMock(return_value=True))

        async def read_before_commit(identity: str) -> Result[PermissionsResponse]:
            await cache.remove(f"auth:permissions:{identity}")
            return Result.success(PermissionsResponse(user_id, frozenset({"users:modify"})))

        query.handle.side_effect = read_before_commit
        await service.get_or_provision_external_user(ExternalIdentityInfo("subject", "a@b.co", "A", "B"))
        query.handle.side_effect = None
        query.handle.return_value = Result.success(PermissionsResponse(user_id, frozenset({"users:read"})))
        for _ in range(2):
            self.assertEqual({"users:read"}, (await service.get_user_permissions("subject")).value.permissions)
        self.assertEqual(2, query.handle.await_count)

    async def test_in_memory_cache_service_set_get_expire_and_remove(self) -> None:
        cache = InMemoryCacheService()
        self.assertIsNone(await cache.get("missing"))
        await cache.set("k1", "v1", ttl_seconds=60)
        self.assertEqual("v1", await cache.get("k1"))
        await cache.remove("k1")
        self.assertIsNone(await cache.get("k1"))

        await cache.set("expiring", "v2", ttl_seconds=0)
        self.assertIsNone(await cache.get("expiring"))

        # An expired entry nobody reads again is swept on a later write.
        await cache.set("abandoned", "v3", ttl_seconds=0)
        await cache.set("kept", "v4", ttl_seconds=60)
        self.assertIn("abandoned", cache._entries)
        cache._next_sweep_at = 0.0
        await cache.set("trigger", "v5", ttl_seconds=60)
        self.assertEqual({"kept", "trigger"}, set(cache._entries))

    async def test_unit_of_work_scope_and_identifier_guard(self) -> None:
        self.assertEqual("orders.outbox_messages", qualified_table("orders", "outbox_messages"))
        with self.assertRaises(ValueError):
            qualified_table("orders; DROP", "outbox_messages")

        self.assertEqual(("", ()), where_clause([]))
        self.assertEqual(
            ("WHERE o.customer_id = %s AND (p.name ILIKE %s OR p.sku ILIKE %s)", (7, "%a%", "%a%")),
            where_clause([("o.customer_id = %s", (7,)), ("(p.name ILIKE %s OR p.sku ILIKE %s)", ("%a%", "%a%"))]),
        )

        scope = ActiveUnitOfWorkScope(conn=object())
        scope.stage(lambda _c: asyncio.sleep(0))
        self.assertEqual(1, len(scope.staged_ops))

    async def test_otlp_http_span_exporter_disabled_and_enabled_flush(self) -> None:
        disabled = OtlpHttpExporter("ModularMonolith.Test", None)
        span = SpanRecord(
            trace_id="4bf92f3577b34da6a3ce929d0e0e4736",
            span_id="00f067aa0ba902b7",
            parent_span_id="11f067aa0ba902b7",
            name="test-span",
            kind=2,
            start_time_unix_nano=1000,
            end_time_unix_nano=2000,
            attributes={"flag": True, "count": 3, "label": "ok"},
            status_error="err",
        )
        disabled.enqueue(span)
        self.assertEqual(0, len(disabled._spans))
        await disabled.start()
        await disabled.stop()

        posted: list[bytes] = []

        class _FakeResponse:
            def __enter__(self) -> _FakeResponse:
                return self

            def __exit__(self, *_args: Any) -> None:
                return None

        def _fake_urlopen(req: urllib.request.Request, timeout: float = 2.0) -> _FakeResponse:
            assert timeout > 0
            assert req.data is not None
            posted.append(bytes(req.data))
            return _FakeResponse()

        exporter = OtlpHttpExporter("ModularMonolith.Test", "http://127.0.0.1:4318")
        with patch.object(urllib.request, "urlopen", side_effect=_fake_urlopen):
            await exporter.start()
            exporter.enqueue(span)
            exporter.enqueue(
                SpanRecord(
                    trace_id=span.trace_id,
                    span_id="22f067aa0ba902b7",
                    parent_span_id=None,
                    name="child-ok",
                    kind=1,
                    start_time_unix_nano=2000,
                    end_time_unix_nano=3000,
                )
            )
            await exporter.stop()

        payload = json.loads(posted[0].decode("utf-8"))
        self.assertEqual(
            "ModularMonolith.Test",
            payload["resourceSpans"][0]["resource"]["attributes"][0]["value"]["stringValue"],
        )

        # The queue is bounded, and a collector that is down loses the batch without raising.
        exporter2 = OtlpHttpExporter("ModularMonolith.Test", "http://127.0.0.1:4318/v1/traces")
        for _ in range(2050):
            exporter2.enqueue(span)
        self.assertEqual(2048, len(exporter2._spans))
        with patch.object(urllib.request, "urlopen", side_effect=OSError("connection refused")) as refused:
            await exporter2.flush()
        refused.assert_called_once()
        self.assertEqual(0, len(exporter2._spans))

    async def test_otlp_exporter_sends_metrics_and_trace_correlated_logs(self) -> None:
        posted: list[tuple[str, dict[str, Any]]] = []

        class _FakeResponse:
            def __enter__(self) -> _FakeResponse:
                return self

            def __exit__(self, *_args: Any) -> None:
                return None

        def _fake_urlopen(req: urllib.request.Request, timeout: float = 2.0) -> _FakeResponse:
            assert req.data is not None
            posted.append((req.full_url, json.loads(bytes(req.data))))
            return _FakeResponse()

        registry = Metrics()
        self.assertEqual([], registry.collect())
        registry.add(OUTBOX_DISPATCHED, 2, {"context": "orders"})
        registry.add(OUTBOX_DISPATCHED, 1, {"context": "orders"})
        registry.add(EVENT_BUS_PUBLISHED, 1, {"topic": "t"})
        registry.add(EVENT_BUS_DELIVERED)
        registry.record(HTTP_SERVER_REQUEST_DURATION, 0.005, {"http.route": "/api/users/me"})
        registry.record(HTTP_SERVER_REQUEST_DURATION, 42, {"http.route": "/api/users/me"})

        exporter = OtlpHttpExporter(
            "ModularMonolith.Test", "http://collector:4318/", registry, metric_interval_seconds=0.05
        )
        app_logger = logging.getLogger("modular_monolith.test.telemetry")
        app_logger.setLevel(logging.DEBUG)
        with patch.object(urllib.request, "urlopen", side_effect=_fake_urlopen):
            await exporter.start()
            with trace_span("logs", parent_traceparent="00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"):
                app_logger.warning("stock is low for %s", "GPU-1")
            try:
                raise ValueError("boom")
            except ValueError:
                app_logger.exception("failed")
            app_logger.info("info")
            app_logger.debug("debug")
            await asyncio.sleep(0.2)
            await exporter.stop()
        app_logger.warning("after stop, nothing is exported")

        by_path: dict[str, list[dict[str, Any]]] = {}
        for url, body in posted:
            by_path.setdefault(url, []).append(body)
        metric_body = by_path["http://collector:4318/v1/metrics"][-1]
        exported = {m["name"]: m for m in metric_body["resourceMetrics"][0]["scopeMetrics"][0]["metrics"]}
        self.assertEqual("3", exported[OUTBOX_DISPATCHED]["sum"]["dataPoints"][0]["asInt"])
        self.assertTrue(exported[OUTBOX_DISPATCHED]["sum"]["isMonotonic"])
        self.assertEqual("{message}", exported[OUTBOX_DISPATCHED]["unit"])
        self.assertEqual("{event}", exported[EVENT_BUS_PUBLISHED]["unit"])
        self.assertEqual("{delivery}", exported[EVENT_BUS_DELIVERED]["unit"])
        point = exported[HTTP_SERVER_REQUEST_DURATION]["histogram"]["dataPoints"][0]
        self.assertEqual("s", exported[HTTP_SERVER_REQUEST_DURATION]["unit"])
        self.assertEqual("2", point["count"])
        self.assertEqual(len(HTTP_DURATION_BOUNDS) + 1, len(point["bucketCounts"]))
        self.assertEqual(("1", "1"), (point["bucketCounts"][0], point["bucketCounts"][-1]))

        records = [
            r
            for body in by_path["http://collector:4318/v1/logs"]
            for r in body["resourceLogs"][0]["scopeLogs"][0]["logRecords"]
            if any(a["value"].get("stringValue") == app_logger.name for a in r["attributes"])
        ]
        self.assertEqual(["WARN", "ERROR", "INFO", "DEBUG"], [r["severityText"] for r in records])
        self.assertEqual([13, 17, 9, 5], [r["severityNumber"] for r in records])
        self.assertEqual("stock is low for GPU-1", records[0]["body"]["stringValue"])
        self.assertEqual("4bf92f3577b34da6a3ce929d0e0e4736", records[0]["traceId"])
        self.assertNotIn("traceId", records[1])
        self.assertIn("boom", json.dumps(records[1]["attributes"]))
        self.assertTrue(by_path["http://collector:4318/v1/traces"])


class DomainInvariantsTests(unittest.TestCase):
    def test_user_creation_external_identity_and_profile_update_domain_events(self) -> None:
        now = utc_now()
        bad_user = User.create("   ", "Elena", "Vance", "HASH", Role.ADMIN, now)
        self.assertTrue(bad_user.is_failure)
        self.assertEqual("Users.InvalidEmail", bad_user.error.code)

        res = User.create("  ADMIN@Example.COM ", " Elena ", " Vance ", "HASH", Role.ADMIN, now)
        self.assertTrue(res.is_success)
        user = res.value
        self.assertEqual("admin@example.com", user.email)
        self.assertEqual(1, len(user.domain_events))
        user.clear_domain_events()

        # Idempotent no-op when name unchanged
        user.update_profile("Elena", "Vance")
        self.assertEqual(0, len(user.domain_events))

        user.update_profile(" Augusta ", "King")
        self.assertEqual(1, len(user.domain_events))
        updated = user.domain_events[0]
        self.assertIsInstance(updated, UserProfileUpdatedDomainEvent)
        self.assertEqual(
            (user.id, "admin@example.com", "Augusta", "King"),
            (updated.user_id, updated.email, updated.first_name, updated.last_name),
        )

        user.set_single_role(Role.CUSTOMER)
        self.assertEqual((Role.CUSTOMER,), user.roles)
        self.assertIsNone(Role.from_name("UnknownRole"))

        bad_ext_id = User.create_from_external_identity("", "a@b.io", "A", "B", Role.CUSTOMER, now)
        self.assertEqual("Users.InvalidIdentityId", bad_ext_id.error.code)
        bad_ext_email = User.create_from_external_identity("sub-1", "", "A", "B", Role.CUSTOMER, now)
        self.assertEqual("Users.InvalidEmail", bad_ext_email.error.code)

        ext_res = User.create_from_external_identity(
            "auth0|123", "EXT@Example.COM", "Ada", "Lovelace", Role.CUSTOMER, now
        )
        self.assertTrue(ext_res.is_success)
        ext_user = ext_res.value
        self.assertIsNone(ext_user.password_hash)
        self.assertEqual("auth0|123", ext_user.identity_id)
        ext_user.link_external_identity("auth0|456")
        self.assertEqual("auth0|456", ext_user.identity_id)
        ext_user.link_external_identity("   ")
        self.assertEqual("auth0|456", ext_user.identity_id)

    def test_catalog_category_and_product_lifecycle_transitions_and_guards(self) -> None:
        now = utc_now()
        bad_cat = Category.create("", "Name", "", now)
        self.assertTrue(bad_cat.is_failure)
        good_cat = Category.create(" Edge-AI ", " Edge AI ", " Desc ", now)
        self.assertTrue(good_cat.is_success)
        self.assertEqual("edge-ai", good_cat.value.slug)

        bad = Product.create_draft(uuid4(), "SKU-1", "Node", "", Decimal("0"), "USD", 500, now)
        self.assertTrue(bad.is_failure)
        self.assertEqual("Catalog.NonPositivePrice", bad.error.code)

        draft_res = Product.create_draft(uuid4(), " sku-1 ", "Node", "", Decimal("1250.5"), "", 500, now)
        self.assertTrue(draft_res.is_success)
        product = draft_res.value
        self.assertEqual(ProductStatus.DRAFT, product.status)
        self.assertEqual("SKU-1", product.sku)
        self.assertEqual("USD", product.currency)

        # Price update on draft does not raise domain event; same price is no-op
        self.assertTrue(product.update_price(Decimal("1250.50"), now).is_success)
        self.assertEqual(0, len(product.domain_events))
        self.assertTrue(product.update_price(Decimal("1260.00"), now).is_success)
        self.assertEqual(0, len(product.domain_events))
        self.assertEqual("Catalog.NonPositivePrice", product.update_price(Decimal("0"), now).error.code)

        # Corrupt unit_price <= 0 guard inside publish
        product.unit_price = Decimal("0")
        self.assertEqual("Catalog.NonPositivePrice", product.publish(now).error.code)
        product.unit_price = Decimal("1260.00")

        self.assertTrue(product.publish(now).is_success)
        self.assertEqual(ProductStatus.ACTIVE, product.status)
        self.assertEqual("Catalog.AlreadyPublished", product.publish(now).error.code)

        product.clear_domain_events()
        self.assertTrue(product.update_price(Decimal("1300.00"), now).is_success)
        self.assertEqual(1, len(product.domain_events))
        self.assertTrue(product.update_details("Node v2", "Updated", 600, now).is_success)

        self.assertTrue(product.discontinue(now).is_success)
        self.assertEqual(ProductStatus.DISCONTINUED, product.status)
        self.assertEqual("Catalog.NotActive", product.discontinue(now).error.code)
        self.assertEqual("Catalog.CannotPublishDiscontinued", product.publish(now).error.code)
        self.assertEqual("Catalog.ProductDiscontinued", product.update_details("X", "", 100, now).error.code)
        self.assertEqual("Catalog.ProductDiscontinued", product.update_price(Decimal("50"), now).error.code)

        # Discontinuing a draft does not emit ProductDiscontinuedDomainEvent
        draft2 = Product.create_draft(uuid4(), "SKU-2", "Draft", "", Decimal("10"), "USD", 100, now).value
        self.assertTrue(draft2.discontinue(now).is_success)
        self.assertEqual(0, len(draft2.domain_events))

    def test_inventory_stock_reservation_low_stock_release_and_commit(self) -> None:
        now = utc_now()
        zero_item, zero_mov = StockItem.provision(uuid4(), "ZERO-1", "Zero Stock", 0, 1, now)
        self.assertIsNone(zero_mov)
        self.assertEqual(0, zero_item.available_quantity)

        item, init_mov = StockItem.provision(uuid4(), "GPU-H200", "Tensor Card", 4, 2, now)
        self.assertIsNotNone(init_mov)
        self.assertEqual(4, item.available_quantity)

        # Reserve invalid qty and over-reservation
        self.assertEqual("Inventory.InvalidQuantity", item.reserve(0, "ORD-1", now).error.code)
        over = item.reserve(5, "ORD-1", now)
        self.assertTrue(over.is_failure)
        self.assertEqual("Inventory.InsufficientStock", over.error.code)

        # Reserving 3 leaves 1 <= reorder_threshold (2) -> raises LowStockDetectedDomainEvent
        res = item.reserve(3, "ORD-1", now)
        self.assertTrue(res.is_success)
        self.assertEqual(1, item.available_quantity)
        self.assertEqual(1, len(item.domain_events))

        # Cannot adjust on-hand below reserved (3)
        bad_adj = item.adjust(-2, None, "Cycle count", now)
        self.assertTrue(bad_adj.is_failure)
        self.assertEqual("Inventory.NegativeOnHand", bad_adj.error.code)

        # Valid adjust with new reorder threshold and default reason
        good_adj = item.adjust(1, 3, "", now)
        self.assertTrue(good_adj.is_success)
        self.assertEqual(3, item.reorder_threshold)
        self.assertEqual("Inventory cycle count adjustment", good_adj.value.reference)

        # Restock invalid qty and valid restock with default ref
        self.assertEqual("Inventory.InvalidQuantity", item.restock(0, "", now).error.code)
        restock_ok = item.restock(2, "", now)
        self.assertTrue(restock_ok.is_success)
        self.assertEqual("Manual warehouse restock", restock_ok.value.reference)

        # Commit 2 dispatched -> 5 on hand, 1 reserved; release 1 -> 5 on hand, 0 reserved
        item.commit_dispatch(2, "SHP-1", now)
        self.assertEqual(5, item.quantity_on_hand)
        self.assertEqual(1, item.quantity_reserved)

        item.release_reservation(1, "ORD-1", now)
        self.assertEqual(5, item.available_quantity)

        # Discontinued cannot be restocked
        item.mark_discontinued(now)
        self.assertEqual("Inventory.DiscontinuedProduct", item.restock(5, "PO-1", now).error.code)

        # StockReservation state transitions
        resv = StockReservation.create_reserved(
            uuid4(),
            "ORD-2",
            "Alice",
            "1 Main St",
            "Austin",
            "USA",
            "78701",
            [ReservedLineSnapshot(item.product_id, item.sku, item.product_name, 1)],
            now,
        )
        self.assertEqual(ReservationStatus.RESERVED, resv.status)
        self.assertEqual(1, len(resv.lines))
        self.assertTrue(resv.mark_released(now))
        self.assertFalse(resv.mark_released(now))
        # A released hold still commits on dispatch: the warehouse started before the cancellation landed.
        self.assertTrue(resv.mark_committed(now))
        self.assertFalse(resv.mark_committed(now))

        resv2 = StockReservation.create_reserved(uuid4(), "ORD-3", "Bob", "1 Main", "Austin", "USA", "78701", [], now)
        self.assertTrue(resv2.mark_committed(now))
        self.assertFalse(resv2.mark_committed(now))

        rej = StockReservation.create_rejected(uuid4(), "ORD-4", "Bob", "Out of stock", now)
        self.assertEqual(ReservationStatus.REJECTED, rej.status)
        self.assertEqual("Inventory.ReservationNotFound", InventoryErrors.reservation_not_found(uuid4()).code)

    def test_order_and_shipment_state_machines_and_edge_cases(self) -> None:
        now = utc_now()
        pid = uuid4()

        cust = Customer.create(uuid4(), " BUYER@Example.COM ", " Liam ", " O'Connor ", now)
        self.assertEqual("Liam O'Connor", cust.full_name)
        self.assertEqual("buyer@example.com", cust.email)

        empty_order = Order.create(uuid4(), "A", "a@b.io", "S", "C", "US", "1", "USD", [], now)
        self.assertEqual(OrderErrors.EMPTY_ITEMS, empty_order.error)

        order_res = Order.create(
            customer_id=uuid4(),
            customer_name="Liam O'Connor",
            customer_email="buyer@example.com",
            shipping_street="742 Evergreen Terrace",
            shipping_city="Austin",
            shipping_country="USA",
            shipping_postal_code="78701",
            currency="USD",
            line_snapshots=[OrderLineSnapshot(pid, "SW-400G", "Switch", 2, Decimal("1250.00"))],
            utc_now=now,
            recipient_name="Receiving Dock B",
        )
        self.assertTrue(order_res.is_success)
        order = order_res.value
        self.assertRegex(order.order_number, r"^ORD-\d{8}-[0-9A-F]{12}$")
        self.assertIsNone(order.idempotency_key)
        self.assertEqual(Decimal("2500.00"), order.total_amount)
        self.assertEqual(OrderStatus.PENDING_STOCK, order.status)

        order.confirm_stock(now)
        self.assertEqual(OrderStatus.CONFIRMED, order.status)
        # Second confirm_stock / reject_no_stock after CONFIRMED are no-ops
        order.confirm_stock(now)
        order.reject_no_stock("late", now)
        self.assertEqual(OrderStatus.CONFIRMED, order.status)

        # Separate rejected order checks
        order_rej = Order.create(
            uuid4(),
            "A",
            "a@b.io",
            "S",
            "C",
            "US",
            "1",
            "USD",
            [OrderLineSnapshot(pid, "SW-400G", "Switch", 1, Decimal("10"))],
            now,
        ).value
        order_rej.reject_no_stock("No stock", now)
        self.assertEqual(OrderStatus.STOCK_REJECTED, order_rej.status)
        order_rej.mark_shipped("UPS", "TRK-1", now)
        self.assertEqual(OrderStatus.STOCK_REJECTED, order_rej.status)

        # Cancel with empty reason defaults cleanly
        order_can = Order.create(
            uuid4(),
            "A",
            "a@b.io",
            "S",
            "C",
            "US",
            "1",
            "USD",
            [OrderLineSnapshot(pid, "SW-400G", "Switch", 1, Decimal("10"))],
            now,
        ).value
        self.assertTrue(order_can.cancel("", now).is_success)
        self.assertEqual("Customer requested cancellation", order_can.cancellation_reason)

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
        self.assertRegex(shipment.shipment_number, r"^SHP-\d{8}-[0-9A-F]{12}$")
        # Cannot deliver before dispatch
        self.assertEqual("Shipments.InvalidTransition", shipment.confirm_delivery(now).error.code)
        self.assertTrue(shipment.start_picking(now).is_success)
        self.assertEqual("Shipments.InvalidTransition", shipment.start_picking(now).error.code)
        self.assertTrue(shipment.mark_packed(now).is_success)
        self.assertTrue(shipment.dispatch("DHL Express", None, now).is_success)
        self.assertEqual(ShipmentStatus.DISPATCHED, shipment.status)
        assert shipment.tracking_code is not None
        self.assertRegex(shipment.tracking_code, r"^TRK-[0-9A-F]{12}$")
        # Fulfilment started is raised once, when the shipment first leaves Pending.
        self.assertEqual(
            ["ShipmentFulfilmentStartedDomainEvent", "ShipmentDispatchedDomainEvent"],
            [type(e).__name__ for e in shipment.domain_events],
        )
        self.assertEqual("Shipments.InvalidTransition", shipment.mark_packed(now).error.code)
        self.assertEqual("Shipments.InvalidTransition", shipment.dispatch("UPS", "T1", now).error.code)

        # Dispatched shipment cannot be cancelled
        self.assertTrue(shipment.cancel_before_fulfilment(now).is_failure)
        self.assertTrue(shipment.confirm_delivery(now).is_success)
        self.assertEqual(ShipmentStatus.DELIVERED, shipment.status)

        # Cancel pending shipment is idempotent
        ship_cancel = Shipment.create(order.id, order.order_number, "A", "S", "C", "US", "1", [], now)
        self.assertTrue(ship_cancel.cancel_before_fulfilment(now).is_success)
        self.assertTrue(ship_cancel.cancel_before_fulfilment(now).is_success)
        self.assertEqual("Shipments.NotFound", ShipmentErrors.not_found(uuid4()).code)

        order.mark_shipped("DHL Express", shipment.tracking_code, now)
        self.assertTrue(order.cancel("Too late", now).is_failure)
        order.mark_delivered(now)
        self.assertEqual(OrderStatus.DELIVERED, order.status)

    @staticmethod
    def _pending_order() -> Order:
        return Order.create(
            customer_id=uuid4(),
            customer_name="Ada Lovelace",
            customer_email="ada@example.com",
            shipping_street="1 Main",
            shipping_city="London",
            shipping_country="UK",
            shipping_postal_code="N1",
            currency="GBP",
            line_snapshots=[OrderLineSnapshot(uuid4(), "SKU-1", "Item", 1, Decimal("50"))],
            utc_now=utc_now(),
        ).value

    def test_order_delivered_before_dispatched_still_gets_carrier_and_tracking_code(self) -> None:
        order = self._pending_order()
        placed = order.updated_at_utc
        delivered_at = placed + timedelta(minutes=1)
        dispatched_at = placed + timedelta(minutes=2)
        order.confirm_stock(placed)
        order.clear_domain_events()

        order.mark_delivered(delivered_at)
        self.assertEqual((OrderStatus.DELIVERED, None, None), (order.status, order.carrier, order.tracking_code))

        order.mark_shipped("DHL Express", "TRK-LATE", dispatched_at)
        self.assertEqual(
            (OrderStatus.DELIVERED, "DHL Express", "TRK-LATE", dispatched_at),
            (order.status, order.carrier, order.tracking_code, order.updated_at_utc),
        )
        self.assertEqual((), order.domain_events)

    def test_order_delivered_while_pending_stock_then_dispatched_then_stock_confirmed_stays_delivered(self) -> None:
        order = self._pending_order()
        placed = order.updated_at_utc
        delivered_at = placed + timedelta(minutes=1)
        dispatched_at = placed + timedelta(minutes=2)

        order.mark_delivered(delivered_at)
        self.assertEqual((OrderStatus.DELIVERED, delivered_at), (order.status, order.updated_at_utc))

        order.mark_shipped("UPS", "TRK-1", dispatched_at)
        # The late order-stock-reserved and a late order-stock-rejected change nothing any more.
        order.confirm_stock(placed + timedelta(minutes=3))
        order.reject_no_stock("late", placed + timedelta(minutes=3))
        self.assertEqual(
            (OrderStatus.DELIVERED, "UPS", "TRK-1", None, dispatched_at),
            (order.status, order.carrier, order.tracking_code, order.rejection_reason, order.updated_at_utc),
        )

    def test_order_redelivered_dispatch_after_delivered_keeps_the_first_carrier_and_tracking_code(self) -> None:
        order = self._pending_order()
        placed = order.updated_at_utc
        dispatched_at = placed + timedelta(minutes=1)
        delivered_at = placed + timedelta(minutes=2)
        order.confirm_stock(placed)

        order.mark_shipped("DHL Express", "TRK-FIRST", dispatched_at)
        self.assertEqual(OrderStatus.SHIPPED, order.status)
        order.mark_shipped("UPS", "TRK-SECOND", delivered_at)
        self.assertEqual(
            ("DHL Express", "TRK-FIRST", dispatched_at),
            (order.carrier, order.tracking_code, order.updated_at_utc),
        )
        order.mark_delivered(delivered_at)
        order.mark_shipped("UPS", "TRK-SECOND", placed + timedelta(minutes=3))
        order.mark_delivered(placed + timedelta(minutes=4))

        self.assertEqual(
            (OrderStatus.DELIVERED, "DHL Express", "TRK-FIRST", delivered_at),
            (order.status, order.carrier, order.tracking_code, order.updated_at_utc),
        )

    def test_order_fulfilment_started_while_pending_stock_blocks_cancel_and_survives_stock_confirmation(self) -> None:
        order = self._pending_order()
        placed = order.updated_at_utc
        started_at = placed + timedelta(minutes=1)
        confirmed_at = placed + timedelta(minutes=2)
        order.clear_domain_events()

        order.mark_fulfilment_started(started_at)
        self.assertEqual(
            (OrderStatus.PENDING_STOCK, started_at, started_at),
            (order.status, order.fulfilment_started_at_utc, order.updated_at_utc),
        )

        refused = order.cancel("too late", confirmed_at)
        self.assertEqual(OrderErrors.FULFILMENT_STARTED, refused.error)
        self.assertEqual((OrderStatus.PENDING_STOCK, None), (order.status, order.cancellation_reason))

        order.confirm_stock(confirmed_at)
        self.assertEqual((OrderStatus.CONFIRMED, started_at), (order.status, order.fulfilment_started_at_utc))

        order.mark_fulfilment_started(placed + timedelta(minutes=3))
        self.assertEqual((started_at, confirmed_at), (order.fulfilment_started_at_utc, order.updated_at_utc))
        self.assertEqual((), order.domain_events)

    def test_order_fulfilment_started_after_dispatch_or_delivery_is_ignored(self) -> None:
        for finish in (Order.mark_delivered, lambda o, at: o.mark_shipped("UPS", "TRK-1", at)):
            order = self._pending_order()
            closed_at = order.updated_at_utc + timedelta(minutes=1)
            finish(order, closed_at)

            order.mark_fulfilment_started(closed_at + timedelta(minutes=1))
            self.assertEqual((None, closed_at), (order.fulfilment_started_at_utc, order.updated_at_utc))

    def test_cancelled_and_stock_rejected_orders_ignore_every_shipment_event(self) -> None:
        cancelled = self._pending_order()
        closed_at = cancelled.updated_at_utc + timedelta(minutes=1)
        self.assertTrue(cancelled.cancel("changed my mind", closed_at).is_success)
        cancelled.confirm_cancellation(closed_at)
        rejected = self._pending_order()
        rejected.reject_no_stock("No stock", closed_at)

        for order, status in ((cancelled, OrderStatus.CANCELLED), (rejected, OrderStatus.STOCK_REJECTED)):
            order.clear_domain_events()
            later = closed_at + timedelta(minutes=1)
            order.mark_fulfilment_started(later)
            order.mark_shipped("UPS", "TRK-1", later)
            order.mark_delivered(later)
            order.mark_shipped("UPS", "TRK-1", later)
            self.assertEqual(
                (status, None, None, None, closed_at),
                (
                    order.status,
                    order.carrier,
                    order.tracking_code,
                    order.fulfilment_started_at_utc,
                    order.updated_at_utc,
                ),
            )
            self.assertEqual((), order.domain_events)


class ApplicationErrorBranchTests(unittest.IsolatedAsyncioTestCase):
    async def test_integration_and_domain_event_handlers_raise_modular_monolith_exception_on_failure(self) -> None:
        now = utc_now()
        err = Error.failure("Test.Boom", "Simulated failure")
        stub = _FailingHandlerStub(err)
        bus = _RecordingEventBus()

        with self.assertRaises(AppException):
            await UserRegisteredDomainEventHandler(stub, bus).handle(  # type: ignore[arg-type]
                UserRegisteredDomainEvent(user_id=uuid4())
            )

        # Catalog domain event handlers publish to bus
        await ProductPublishedDomainEventHandler(bus).handle(
            ProductPublishedDomainEvent(
                product_id=uuid4(),
                sku="S1",
                name="N1",
                unit_price=Decimal("10"),
                currency="USD",
            )
        )
        await ProductPriceUpdatedDomainEventHandler(bus).handle(
            ProductPriceUpdatedDomainEvent(
                product_id=uuid4(),
                sku="S1",
                previous_unit_price=Decimal("10"),
                new_unit_price=Decimal("12"),
                currency="USD",
            )
        )
        await ProductDiscontinuedDomainEventHandler(bus).handle(
            ProductDiscontinuedDomainEvent(product_id=uuid4(), sku="S1")
        )
        self.assertEqual(3, len(bus.events))

        # Empty catalog public api + empty orders overview
        self.assertEqual({}, await CatalogPublicApiService(_EmptyDbExecutor()).get_active_products_by_ids([]))
        ov = await GetOrdersOverviewQueryHandler(_EmptyDbExecutor()).handle()
        self.assertTrue(ov.is_success)
        self.assertEqual(0, ov.value.total_orders)

        # Inventory IE handlers raise AppException when inner command fails
        with self.assertRaises(AppException):
            await InvProductPublishedHandler(stub, DemoOpeningStock()).handle(  # type: ignore[arg-type]
                ProductPublishedIntegrationEvent(uuid4(), now, uuid4(), "S", "N", Decimal("1"), "USD")
            )
        with self.assertRaises(AppException):
            await InvProductDiscontinuedHandler(stub).handle(  # type: ignore[arg-type]
                ProductDiscontinuedIntegrationEvent(uuid4(), now, uuid4(), "S")
            )
        with self.assertRaises(AppException):
            await InvOrderPlacedHandler(stub).handle(  # type: ignore[arg-type]
                OrderPlacedIntegrationEvent(
                    uuid4(),
                    now,
                    uuid4(),
                    "O1",
                    uuid4(),
                    "C",
                    "c@b.io",
                    "S",
                    "C",
                    "US",
                    "1",
                    (OrderLineItemContract(uuid4(), "S", "N", 1, Decimal("1")),),
                )
            )
        with self.assertRaises(AppException):
            await InvOrderCancellationAcceptedHandler(stub).handle(  # type: ignore[arg-type]
                OrderCancellationAcceptedIntegrationEvent(uuid4(), now, uuid4(), "O1")
            )
        with self.assertRaises(AppException):
            await InvShipmentDispatchedHandler(stub).handle(  # type: ignore[arg-type]
                ShipmentDispatchedIntegrationEvent(uuid4(), now, uuid4(), "SHP-1", uuid4(), "DHL", "TRK-1")
            )

        # Orders IE handlers raise AppException when inner command fails
        with self.assertRaises(AppException):
            await UserRegisteredIntegrationEventHandler(stub).handle(  # type: ignore[arg-type]
                UserRegisteredIntegrationEvent(uuid4(), now, uuid4(), "a@b.io", "A", "B")
            )
        with self.assertRaises(AppException):
            await UserProfileUpdatedIntegrationEventHandler(stub).handle(  # type: ignore[arg-type]
                UserProfileUpdatedIntegrationEvent(uuid4(), now, uuid4(), "a@b.io", "A", "B")
            )
        with self.assertRaises(AppException):
            await OrderStockReservedIntegrationEventHandler(stub).handle(  # type: ignore[arg-type]
                OrderStockReservedIntegrationEvent(uuid4(), now, uuid4(), "O1", "C", "S", "C", "US", "1", ())
            )
        with self.assertRaises(AppException):
            await OrderStockRejectedIntegrationEventHandler(stub).handle(  # type: ignore[arg-type]
                OrderStockRejectedIntegrationEvent(uuid4(), now, uuid4(), "O1", "shortage")
            )
        with self.assertRaises(AppException):
            await ShipmentDispatchedIntegrationEventHandler(stub).handle(  # type: ignore[arg-type]
                ShipmentDispatchedIntegrationEvent(uuid4(), now, uuid4(), "SHP-1", uuid4(), "DHL", "TRK-1")
            )
        with self.assertRaises(AppException):
            await ShipmentDeliveredIntegrationEventHandler(stub).handle(  # type: ignore[arg-type]
                ShipmentDeliveredIntegrationEvent(uuid4(), now, uuid4(), "SHP-1", uuid4(), now)
            )
        with self.assertRaises(AppException):
            await ShipmentFulfilmentStartedIntegrationEventHandler(stub).handle(  # type: ignore[arg-type]
                ShipmentFulfilmentStartedIntegrationEvent(uuid4(), now, uuid4(), "SHP-1", uuid4())
            )
        with self.assertRaises(AppException):
            await OrderCancellationAcceptedIntegrationEventHandler(stub).handle(  # type: ignore[arg-type]
                OrderCancellationAcceptedIntegrationEvent(uuid4(), now, uuid4(), "O1")
            )
        accepted_bus = _RecordingEventBus()
        await OrderCancellationAcceptedDomainEventHandler(accepted_bus).handle(  # type: ignore[arg-type]
            OrderCancellationAcceptedDomainEvent(order_id=uuid4(), order_number="O1")
        )
        self.assertIsInstance(accepted_bus.events[0], OrderCancellationAcceptedIntegrationEvent)
        fulfilment_bus = _RecordingEventBus()
        await ShipmentFulfilmentStartedDomainEventHandler(fulfilment_bus).handle(  # type: ignore[arg-type]
            ShipmentFulfilmentStartedDomainEvent(shipment_id=uuid4(), shipment_number="SHP-1", order_id=uuid4())
        )
        self.assertIsInstance(fulfilment_bus.events[0], ShipmentFulfilmentStartedIntegrationEvent)

        # Shipments IE handlers raise AppException when inner command fails
        with self.assertRaises(AppException):
            await ShipOrderStockReservedHandler(stub).handle(  # type: ignore[arg-type]
                OrderStockReservedIntegrationEvent(uuid4(), now, uuid4(), "O1", "C", "S", "C", "US", "1", ())
            )
        with self.assertRaises(AppException):
            await ShipOrderCancelledHandler(stub).handle(  # type: ignore[arg-type]
                OrderCancelledIntegrationEvent(uuid4(), now, uuid4(), "O1", "reason")
            )

        # Reference error helpers
        self.assertEqual("Users.NotFound", UserErrors.not_found(uuid4()).code)
        self.assertEqual("Catalog.CategoryNotFound", CatalogErrors.category_not_found(uuid4()).code)

    async def test_profile_updated_integration_event_carries_the_users_email(self) -> None:
        user = User.create("Ada@Example.com", "Ada", "Byron", "HASH", Role.CUSTOMER, utc_now()).value
        user.clear_domain_events()
        user.update_profile("Ada", "Lovelace")
        domain_event = user.domain_events[0]

        bus = _RecordingEventBus()
        await UserProfileUpdatedDomainEventHandler(bus).handle(domain_event)  # type: ignore[arg-type]

        self.assertEqual(
            [
                UserProfileUpdatedIntegrationEvent(
                    id=domain_event.id,
                    occurred_on_utc=domain_event.occurred_on_utc,
                    user_id=user.id,
                    email="ada@example.com",
                    first_name="Ada",
                    last_name="Lovelace",
                )
            ],
            bus.events,
        )
        # The same property name as the email of the user-registered event.
        registered = UserRegisteredIntegrationEvent(uuid4(), utc_now(), user.id, user.email, "Ada", "Byron")
        payload = encode(bus.events[0])
        self.assertEqual("ada@example.com", payload["email"])
        self.assertEqual(set(encode(registered)), set(payload))


class ReviewHardeningTests(unittest.IsolatedAsyncioTestCase):
    def test_new_uuid_is_a_time_ordered_uuid_v7(self) -> None:
        from modular_monolith.common.domain import new_uuid

        first = new_uuid(1_700_000_000_000)
        second = new_uuid(1_700_000_000_001)
        self.assertEqual(7, first.version)
        self.assertRegex(str(first), r"^018bcfe5-6800-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$")
        self.assertLess(str(first), str(second))
        self.assertEqual(7, new_uuid().version)

    def test_trusted_proxies_resolve_the_rightmost_untrusted_hop(self) -> None:
        from modular_monolith.common.trusted_proxies import TrustedProxies

        proxies = TrustedProxies.parse(" 172.16.0.0/12, 10.1.2.3 ,, fd00::/8, ::ffff:192.0.2.1 ")
        cases = [
            ("172.18.0.5", "198.51.100.7, 203.0.113.9, 172.18.0.3", "203.0.113.9"),
            ("127.0.0.1", "203.0.113.9", "203.0.113.9"),
            ("::ffff:172.18.0.5", "203.0.113.9", "203.0.113.9"),
            ("10.1.2.3", "10.1.2.3", "10.1.2.3"),
            ("198.51.100.1", "203.0.113.9", "198.51.100.1"),
            ("172.18.0.5", None, "172.18.0.5"),
            ("172.18.0.5", "not-an-ip, 203.0.113.9", "203.0.113.9"),
            ("172.18.0.5", "203.0.113.9, not-an-ip", "172.18.0.5"),
            ("fd00::1", "2001:db8::5", "2001:db8::5"),
            ("192.0.2.1", "203.0.113.9", "203.0.113.9"),
            ("testclient", "203.0.113.9", "testclient"),
        ]
        for peer, forwarded, expected in cases:
            self.assertEqual(expected, proxies.client_ip(peer, forwarded), f"{peer} / {forwarded}")
        self.assertEqual("10.0.0.1", TrustedProxies.parse(None).client_ip("10.0.0.1", "203.0.113.9"))
        for bad in ("10.0.0.0/99", "not-an-ip", "10.0.0.0/x"):
            with self.assertRaisesRegex(ValueError, "ForwardedHeaders__TrustedProxies"):
                TrustedProxies.parse(bad)
        dev = {"ASPNETCORE_ENVIRONMENT": "Development"}
        bad_proxies = {**dev, "ForwardedHeaders__TrustedProxies": "nope"}
        with patch.dict(os.environ, bad_proxies, clear=True), self.assertRaises(ValueError):
            AppSettings.from_env()
        retention = {**dev, "Outbox__RetentionDays": "0", "ForwardedHeaders__TrustedProxies": "10.0.0.0/8"}
        with patch.dict(os.environ, retention, clear=True):
            settings = AppSettings.from_env()
        self.assertEqual(0, settings.outbox_retention_days)
        self.assertEqual("203.0.113.9", settings.trusted_proxies.client_ip("10.9.9.9", "203.0.113.9"))

    def test_paging_is_clamped_and_serialized(self) -> None:
        from modular_monolith.common.kernel import normalize_paging

        self.assertEqual((1, 25, 0), normalize_paging(None, None))
        self.assertEqual((1, 100, 0), normalize_paging(0, 500))
        self.assertEqual((3, 1, 2), normalize_paging(3, 0))
        paged = PagedList(items=[1, 2], page=2, page_size=2, total_count=5)
        self.assertEqual(
            {"items": [2, 4], "page": 2, "pageSize": 2, "totalCount": 5, "hasNextPage": True, "hasPreviousPage": True},
            paged.to_json(lambda i: i * 2),
        )

    def test_demo_opening_stock_is_empty_until_enabled(self) -> None:
        from modular_monolith.modules.inventory.features.demo_opening_stock import DemoOpeningStock, OpeningLevel

        stock = DemoOpeningStock()
        self.assertEqual(OpeningLevel(0, 0), stock.level_for("SRV-BLADE-X2"))
        stock.enable()
        self.assertEqual(OpeningLevel(18, 5), stock.level_for(" srv-blade-x2 "))
        self.assertEqual(OpeningLevel(0, 0), stock.level_for("UNKNOWN"))

    def test_cancel_is_refused_once_fulfilment_started_and_released_holds_still_dispatch(self) -> None:
        now = utc_now()
        later = now + timedelta(minutes=1)
        order = Order.create(
            customer_id=uuid4(),
            customer_name="Ada",
            customer_email="ada@example.com",
            shipping_street="1 Main",
            shipping_city="London",
            shipping_country="UK",
            shipping_postal_code="N1",
            currency="GBP",
            line_snapshots=[OrderLineSnapshot(uuid4(), "SKU-1", "Item", 1, Decimal("50"))],
            utc_now=now,
            idempotency_key=" retry-1 ",
        ).value
        self.assertEqual("retry-1", order.idempotency_key)
        order.confirm_stock(now)
        order.mark_fulfilment_started(now)
        order.mark_fulfilment_started(later)
        self.assertEqual(now, order.fulfilment_started_at_utc)
        refused = order.cancel("too late", now)
        self.assertEqual("Orders.FulfilmentStarted", refused.error.code)
        self.assertEqual(OrderStatus.CONFIRMED, order.status)

        item, _ = StockItem.provision(uuid4(), "SKU-R", "Released", 5, 1, now)
        self.assertTrue(item.reserve(2, "ORD-OTHER", now).is_success)
        movement = item.dispatch_released(3, "SHP-1", now)
        self.assertEqual((2, 2), (item.quantity_on_hand, item.quantity_reserved))
        self.assertEqual(-3, movement.quantity_delta)
        self.assertEqual("Dispatched in shipment SHP-1 after its order was cancelled", movement.reference)
        self.assertEqual(-2, item.dispatch_released(10, "SHP-2", now).quantity_delta)

    def test_a_failed_outbox_message_is_retried_soon_while_it_is_young(self) -> None:
        from modular_monolith.common.outbox import next_outbox_attempt

        # (attempts, age, longest delay, attempts after it, delay), in seconds
        for attempts, age, longest, expected_attempts, expected_delay in (
            (0, 0, 30, 1, 1),
            (0, -60, 30, 1, 1),  # clocks of two instances can differ
            (1, 20, 30, 1, 5),
            (1, 44, 30, 2, 11),
            (3, 116, 30, 4, 29),
            (4, 120, 30, 5, 30),  # from here on every attempt counts and waits the full delay
            (9, 3600, 30, 10, 30),
            (0, 0, 1, 1, 1),
            (1, 0, 1, 2, 1),
            (1, 0, 0, 2, 0),
        ):
            with self.subTest(attempts=attempts, age=age, longest=longest):
                self.assertEqual((expected_attempts, expected_delay), next_outbox_attempt(attempts, age, longest))

    async def test_outbox_purge_is_disabled_when_retention_is_zero(self) -> None:
        from modular_monolith.common.database import ModuleDatabase
        from modular_monolith.common.outbox import OutboxOptions, OutboxProcessor

        processor = OutboxProcessor(ModuleDatabase(None, "Orders", "orders", "OrdersDbContext"), OutboxOptions(1, 0, 0))
        self.assertEqual(0, await processor.purge_expired())
        # Not due yet: nothing runs and the schedule is unchanged.
        far = time.monotonic() + 1000
        self.assertEqual(far, await processor._purge_if_due(far))
        # Due: a failing purge is logged and rescheduled an hour out instead of stopping the outbox loop.

        class _BrokenPool:
            def connection(self) -> Any:
                raise RuntimeError("pool offline")

        broken = OutboxProcessor(
            ModuleDatabase(_BrokenPool(), "Orders", "orders", "OrdersDbContext"), OutboxOptions(1, 0, 7)
        )
        with self.assertLogs("modular_monolith.outbox", level="WARNING"):
            next_run = await broken._purge_if_due(0.0)
        self.assertGreater(next_run, time.monotonic() + 3000)
        self.assertEqual(next_run + 0, await processor._purge_if_due(next_run))


class AuthRateLimitTests(unittest.TestCase):
    def test_sweep_removes_expired_clients_without_scanning_on_every_request(self) -> None:
        limiter = FixedWindowRateLimiter(permit_limit=1, window_seconds=60)
        for index in range(10_002):
            limiter._try_acquire(str(index), 0)
        windows = limiter._windows
        limiter._try_acquire("active", 50)
        self.assertIs(windows, limiter._windows)
        limiter._try_acquire("new", 60)
        self.assertEqual({"active", "new"}, set(limiter._windows))
        self.assertEqual(49, limiter._try_acquire("active", 61))

    def test_fixed_window_limits_each_client_and_resets(self) -> None:
        limiter = FixedWindowRateLimiter(permit_limit=2, window_seconds=60)
        self.assertIsNone(limiter._try_acquire("a", 0.0))
        self.assertIsNone(limiter._try_acquire("a", 1.0))
        retry_after = limiter._try_acquire("a", 2.0)
        self.assertIsNotNone(retry_after)
        self.assertAlmostEqual(58.0, retry_after or 0.0)
        self.assertIsNone(limiter._try_acquire("b", 2.0))
        self.assertIsNone(limiter._try_acquire("a", 61.0))


class SerializationTests(unittest.TestCase):
    def test_events_round_trip_through_the_camel_case_wire_format(self) -> None:
        event = SampleOrderPlacedIntegrationEvent(id=uuid4(), occurred_on_utc=utc_now(), order_number="ORD-1")
        data = encode(event)
        self.assertEqual({"id", "occurredOnUtc", "orderNumber"}, set(data))
        self.assertEqual(event, decode(SampleOrderPlacedIntegrationEvent, json.loads(json.dumps(data))))

    def test_event_money_is_read_from_a_number_and_from_a_string(self) -> None:
        for raw in ("1999.90", '"1999.90"'):
            with self.subTest(raw=raw):
                data = {**encode(OrderLineItemContract(uuid4(), "SKU-1", "Item", 1, Decimal("1")))}
                data["unitPrice"] = json.loads(raw)
                self.assertEqual(Decimal("1999.90"), decode(OrderLineItemContract, data).unit_price)


class EventMoneyTests(unittest.TestCase):
    def test_event_money_is_written_as_an_exact_json_number(self) -> None:
        for amount in (Decimal("1999.90"), Decimal("9999999999999999.99")):
            with self.subTest(amount=amount):
                line = OrderLineItemContract(uuid4(), "SKU-1", "Item", 1, amount)
                text = to_json(encode(line))
                self.assertIn(f'"unitPrice":{amount}', text)
                self.assertEqual(line, decode(OrderLineItemContract, from_json(text)))


class UnhandledExceptionTests(unittest.TestCase):
    def test_an_unexpected_exception_keeps_cors_and_trace_headers_and_is_counted(self) -> None:
        from fastapi import FastAPI
        from fastapi.middleware.cors import CORSMiddleware
        from fastapi.testclient import TestClient

        from modular_monolith.api import main as api_main
        from modular_monolith.common.web import register_exception_handlers

        app = FastAPI()
        register_exception_handlers(app)
        app.add_middleware(CORSMiddleware, allow_origins=["http://localhost:3000"])
        app.add_middleware(api_main.W3cTracingMiddleware)

        @app.get("/boom")
        async def _boom() -> None:
            raise TimeoutError

        spans: list[SpanRecord] = []
        registry = Metrics()
        set_span_sink(spans.append)
        self.addCleanup(set_span_sink, None)
        with (
            patch.object(api_main, "metrics", registry),
            self.assertLogs("modular_monolith.web", level="ERROR"),
            TestClient(app, raise_server_exceptions=False) as client,
        ):
            response = client.get("/boom", headers={"Origin": "http://localhost:3000"})
        self.assertEqual(500, response.status_code)
        self.assertEqual("Server failure", response.json()["title"])
        self.assertEqual("http://localhost:3000", response.headers["access-control-allow-origin"])
        self.assertIn(spans[0].span_id, response.headers["traceparent"])
        self.assertEqual("TimeoutError", spans[0].status_error)
        point = registry.collect()[0]["histogram"]["dataPoints"][0]
        self.assertIn({"key": "http.response.status_code", "value": {"stringValue": "500"}}, point["attributes"])


class RabbitMqHeaderTests(unittest.IsolatedAsyncioTestCase):
    async def test_invalid_trace_header_does_not_block_an_otherwise_valid_delivery(self) -> None:
        from types import SimpleNamespace
        from unittest.mock import AsyncMock

        runtime = create_event_bus(EventBusConfig(transport="RabbitMq"))
        handler = AsyncMock()
        runtime.subscriptions.subscribe(SampleOrderPlacedIntegrationEvent, "orders", "Handler", handler)
        event = _sample_event("Order")
        message = SimpleNamespace(body=json.dumps(encode(event)).encode(), headers={"traceparent": b"\xff"})
        self.assertTrue(await runtime.bus._handle(runtime.subscriptions.all()[0], message))
        handler.assert_awaited_once_with(event)

    async def test_event_money_is_published_as_a_json_number(self) -> None:
        from unittest.mock import AsyncMock

        bus = create_event_bus(EventBusConfig(transport="RabbitMq")).bus
        bus._exchange = AsyncMock()
        price = Decimal("90071992547409.93")
        await bus.publish(ProductPublishedIntegrationEvent(uuid4(), utc_now(), uuid4(), "SKU-1", "Item", price, "USD"))
        body = json.loads(bus._exchange.publish.await_args.args[0].body, parse_float=Decimal)
        self.assertEqual(price, body["unitPrice"])
        self.assertIsInstance(body["unitPrice"], Decimal)


def _in_memory_bus(attempts: int = 3, consumer_concurrency: int = 4) -> Any:
    return create_event_bus(
        EventBusConfig(
            transport="InMemory",
            options=EventBusOptions(
                channel_capacity=32,
                max_delivery_attempts=attempts,
                initial_retry_delay_ms=5,
                consumer_concurrency=consumer_concurrency,
            ),
        )
    )


def _sample_event(order_number: str) -> SampleOrderPlacedIntegrationEvent:
    return SampleOrderPlacedIntegrationEvent(id=uuid4(), occurred_on_utc=utc_now(), order_number=order_number)


class InMemoryEventBusTests(unittest.IsolatedAsyncioTestCase):
    async def test_stop_releases_active_queued_and_blocked_publishers_and_allows_restart(self) -> None:
        runtime = _in_memory_bus(consumer_concurrency=1)
        entered, release = asyncio.Event(), asyncio.Event()
        delivered: list[str] = []

        async def consume(event: SampleOrderPlacedIntegrationEvent) -> None:
            entered.set()
            await release.wait()
            delivered.append(event.order_number)

        runtime.subscriptions.subscribe(SampleOrderPlacedIntegrationEvent, "orders", "Handler", consume)
        bus = runtime.bus
        await bus.start()
        self.addAsyncCleanup(bus.stop)
        publishers = [asyncio.create_task(bus.publish(_sample_event(str(i)))) for i in range(40)]
        async with asyncio.timeout(5):
            await entered.wait()
            self.assertEqual(32, await bus.pending_count("orders"))
            await bus.stop()
            await asyncio.gather(*publishers, return_exceptions=True)
            self.assertTrue(all(task.cancelled() for task in publishers))
            with self.assertRaisesRegex(RuntimeError, "has not started"):
                await bus.publish(_sample_event("stopped"))
            await bus.start()
            release.set()
            await bus.publish(_sample_event("restarted"))
        self.assertEqual(["restarted"], delivered)

    def test_build_topic_name_converts_integration_event_names_to_kebab_case(self) -> None:
        self.assertEqual("sample-order-placed", build_topic_name(SampleOrderPlacedIntegrationEvent))
        self.assertEqual("order-stock-reserved", build_topic_name("OrderStockReservedIntegrationEvent"))
        self.assertEqual("user-registered", build_topic_name("UserRegisteredIntegrationEvent"))
        self.assertEqual("custom-event", build_topic_name("CustomEvent"))

    async def test_a_failing_subscription_gets_one_attempt_per_delivery_until_it_succeeds(self) -> None:
        """A subscription that fails every event must not make the outbox wait through its retries on each."""
        subscriptions = Subscriptions()
        healthy = calls = 0
        failing = True

        async def _healthy_sub(_ev: SampleOrderPlacedIntegrationEvent) -> None:
            nonlocal healthy
            healthy += 1

        async def _failing_sub(_ev: SampleOrderPlacedIntegrationEvent) -> None:
            nonlocal calls
            calls += 1
            if failing:
                raise RuntimeError("Schema unavailable")

        subscriptions.subscribe(SampleOrderPlacedIntegrationEvent, "orders.healthy", "Healthy", _healthy_sub)
        subscriptions.subscribe(SampleOrderPlacedIntegrationEvent, "shipments.failing", "Failing", _failing_sub)
        dispatcher = SubscriptionDispatcher(EventBusOptions(initial_retry_delay_ms=0, consumer_concurrency=1))
        bus = InMemoryEventBus(subscriptions, dispatcher)
        await bus.start()
        self.addAsyncCleanup(bus.stop)

        async def _attempts() -> int:
            nonlocal calls
            calls = 0
            if failing:
                with self.assertRaisesRegex(RuntimeError, "dead-lettered event"):
                    await bus.publish(_sample_event("X"))
            else:
                await bus.publish(_sample_event("X"))
            return calls

        with self.assertLogs("modular_monolith.event_bus", level="WARNING"):
            # One consumer: 20 dead letters in a row make the subscription count as failing.
            self.assertEqual([3] * 20, [await _attempts() for _ in range(20)])
            self.assertEqual(1, await _attempts())
            self.assertEqual(21, healthy)
            self.assertEqual([3] * 20 + [1], [d.attempts for d in dispatcher.dead_letters()])

            # RabbitMQ rejects an exhausted message into a queue that only an operator empties, and nobody waits there.
            calls = 0
            sub = next(s for s in subscriptions.all() if s.name == "shipments.failing")
            self.assertFalse(await dispatcher.deliver(sub, _sample_event("X"), None, "rabbitmq"))
            self.assertEqual(3, calls)

            # The first success brings the retries back.
            failing = False
            self.assertEqual(1, await _attempts())
            failing = True
            self.assertEqual(3, await _attempts())

    async def test_topic_isolation_retries_and_dead_letter_replay(self) -> None:
        runtime = _in_memory_bus()
        bus, subscriptions, diagnostics = runtime.bus, runtime.subscriptions, runtime.diagnostics
        self.assertEqual("in-memory", bus.transport_name)
        healthy_received: list[str] = []
        flaky_attempts = 0
        poison_fail = True

        async def _healthy_sub(ev: SampleOrderPlacedIntegrationEvent) -> None:
            healthy_received.append(ev.order_number)

        async def _flaky_sub(_ev: SampleOrderPlacedIntegrationEvent) -> None:
            nonlocal flaky_attempts
            flaky_attempts += 1
            if flaky_attempts < 2:
                raise RuntimeError("Transient DB timeout")

        async def _poison_sub(_ev: SampleOrderPlacedIntegrationEvent) -> None:
            if poison_fail:
                raise RuntimeError("Downstream schema unavailable")

        with self.assertRaises(ValueError):
            subscriptions.subscribe(SampleOrderPlacedIntegrationEvent, "   ", "EmptySub", _healthy_sub)
        subscriptions.subscribe(SampleOrderPlacedIntegrationEvent, "orders.healthy", "HealthyHandler", _healthy_sub)
        with self.assertRaises(ValueError):
            subscriptions.subscribe(SampleOrderPlacedIntegrationEvent, "ORDERS.HEALTHY", "HealthyHandler", _healthy_sub)
        subscriptions.subscribe(SampleOrderPlacedIntegrationEvent, "inventory.flaky", "FlakyHandler", _flaky_sub)
        subscriptions.subscribe(SampleOrderPlacedIntegrationEvent, "shipments.poison", "PoisonHandler", _poison_sub)

        unsubscribed = UnsubscribedCatalogUpdatedIntegrationEvent(id=uuid4(), occurred_on_utc=utc_now(), sku="X")
        with self.assertRaisesRegex(RuntimeError, "has not started"):
            await bus.publish(unsubscribed)

        await bus.start()
        await bus.start()  # idempotent start
        try:
            with self.assertRaises(RuntimeError):
                subscriptions.subscribe(SampleOrderPlacedIntegrationEvent, "late.sub", "LateHandler", _healthy_sub)

            await bus.publish(unsubscribed)
            event = SampleOrderPlacedIntegrationEvent(id=uuid4(), occurred_on_utc=utc_now(), order_number="ORD-100")
            # Publish waits for every subscriber and fails when one dead-letters, so the outbox retries the row.
            with self.assertLogs("modular_monolith.event_bus", level="WARNING") as bus_logs:
                with self.assertRaisesRegex(RuntimeError, "dead-lettered event"):
                    await bus.publish(event)
                self.assertTrue(await diagnostics.wait_for_idle(3.0))
            self.assertTrue(any("dead-lettered" in line for line in bus_logs.output))

            snap = await diagnostics.snapshot()
            self.assertEqual(["ORD-100"], healthy_received)
            self.assertEqual(2, flaky_attempts)
            self.assertEqual(2, snap.total_published)
            self.assertEqual(2, snap.total_delivered)
            self.assertEqual(3, snap.total_retried)  # 1 retry on flaky + 2 retries on poison
            self.assertEqual(1, snap.total_dead_lettered)
            self.assertEqual(0, snap.active_in_flight)
            dead_letters = diagnostics.dead_letters()
            self.assertEqual(1, len(dead_letters))
            self.assertEqual("shipments.poison", dead_letters[0].subscription_name)

            # A redelivery that dead-letters again keeps the same stable id.
            with self.assertLogs("modular_monolith.event_bus", level="WARNING"), self.assertRaises(RuntimeError):
                await bus.publish(event)
            self.assertEqual([dead_letters[0].id], [item.id for item in diagnostics.dead_letters()])

            unknown = await diagnostics.replay_dead_letter(uuid4())
            self.assertEqual(ErrorType.NOT_FOUND, unknown.error.error_type)
            with self.assertLogs("modular_monolith.event_bus", level="WARNING"):
                again = await diagnostics.replay_dead_letter(dead_letters[0].id)
            self.assertEqual(
                Error.conflict("EventBus.ReplayFailed", "The handler failed again: Downstream schema unavailable"),
                again.error,
            )
            # A failed replay keeps the dead letter and its id.
            self.assertEqual([dead_letters[0].id], [item.id for item in diagnostics.dead_letters()])
            poison_fail = False
            self.assertTrue((await diagnostics.replay_dead_letter(dead_letters[0].id)).is_success)
            self.assertTrue(await diagnostics.wait_for_idle(3.0))
            self.assertEqual([], diagnostics.dead_letters())

            # The in-memory bus has nothing to redrive.
            self.assertEqual(0, await diagnostics.redrive("shipments.poison"))
            self.assertIsNone(await diagnostics.redrive("nobody.listens"))
        finally:
            await bus.stop()

    async def test_consumer_concurrency_handles_deliveries_of_one_subscription_together(self) -> None:
        concurrency = 4
        runtime = _in_memory_bus(attempts=2, consumer_concurrency=concurrency)
        bus, diagnostics = runtime.bus, runtime.diagnostics
        # The barrier opens only when `concurrency` handlers are inside the handler at the same time.
        all_inside = asyncio.Barrier(concurrency)
        release = {name: asyncio.Event() for name in ("A", "B", "C", "POISON", "LATE-1", "LATE-2")}
        first_four = {"A", "B", "C", "POISON"}
        in_flight = peak = 0

        async def _handler(ev: SampleOrderPlacedIntegrationEvent) -> None:
            nonlocal in_flight, peak
            in_flight += 1
            peak = max(peak, in_flight)
            try:
                if ev.order_number in first_four:
                    first_four.remove(ev.order_number)  # the retry of POISON does not wait again
                    await all_inside.wait()
                await release[ev.order_number].wait()
                if ev.order_number == "POISON":
                    raise RuntimeError("Downstream schema unavailable")
            finally:
                in_flight -= 1

        runtime.subscriptions.subscribe(
            SampleOrderPlacedIntegrationEvent, "orders.parallel", "ParallelHandler", _handler
        )
        await bus.start()
        try:
            publishes = {name: asyncio.create_task(bus.publish(_sample_event(name))) for name in sorted(first_four)}
            async with asyncio.timeout(5):
                while in_flight < concurrency or all_inside.n_waiting:
                    await asyncio.sleep(0)
            self.assertEqual(concurrency, peak)

            # Two more wait in the subscription's one queue, because every consumer is busy.
            publishes |= {name: asyncio.create_task(bus.publish(_sample_event(name))) for name in ("LATE-1", "LATE-2")}
            async with asyncio.timeout(5):
                while await bus.pending_count("orders.parallel") < 2:
                    await asyncio.sleep(0)
            snap = await diagnostics.snapshot()
            self.assertEqual((concurrency, 2), (snap.active_in_flight, snap.subscriptions[0].pending_messages))
            self.assertFalse(any(task.done() for task in publishes.values()))

            # Each publish completes when its own delivery is handled, whatever the others are doing.
            release["B"].set()
            await asyncio.wait_for(publishes["B"], 5)
            self.assertEqual(["B"], [name for name, task in publishes.items() if task.done()])

            # A dead-lettered delivery fails its own publish and no other.
            release["POISON"].set()
            with (
                self.assertLogs("modular_monolith.event_bus", level="WARNING"),
                self.assertRaisesRegex(RuntimeError, "dead-lettered event"),
            ):
                await asyncio.wait_for(publishes["POISON"], 5)
            self.assertEqual({"B", "POISON"}, {name for name, task in publishes.items() if task.done()})

            for name in ("A", "C", "LATE-1", "LATE-2"):
                release[name].set()
                await asyncio.wait_for(publishes[name], 5)
            self.assertTrue(await diagnostics.wait_for_idle(3.0))
            snap = await diagnostics.snapshot()
            self.assertEqual(concurrency, peak)
            self.assertEqual(
                (6, 5, 1, 1), (snap.total_published, snap.total_delivered, snap.total_retried, snap.total_dead_lettered)
            )
            self.assertEqual((0, 0), (snap.active_in_flight, snap.subscriptions[0].pending_messages))
            self.assertEqual(["orders.parallel"], [d.subscription_name for d in diagnostics.dead_letters()])
        finally:
            for gate in release.values():
                gate.set()
            await bus.stop()

    async def test_consumer_concurrency_of_one_handles_one_delivery_at_a_time_in_publish_order(self) -> None:
        # Values below 1 mean 1.
        runtime = _in_memory_bus(attempts=1, consumer_concurrency=0)
        handled: list[str] = []
        in_flight = peak = 0

        async def _handler(ev: SampleOrderPlacedIntegrationEvent) -> None:
            nonlocal in_flight, peak
            in_flight += 1
            peak = max(peak, in_flight)
            await asyncio.sleep(0)  # give another delivery the chance to overlap
            handled.append(ev.order_number)
            in_flight -= 1

        runtime.subscriptions.subscribe(SampleOrderPlacedIntegrationEvent, "orders.serial", "SerialHandler", _handler)
        await runtime.bus.start()
        try:
            names = [f"ORD-{index:02d}" for index in range(20)]
            await asyncio.wait_for(asyncio.gather(*(runtime.bus.publish(_sample_event(name)) for name in names)), 5)
            self.assertEqual(names, handled)
            self.assertEqual(1, peak)
        finally:
            await runtime.bus.stop()

    async def test_wait_for_idle_returns_false_when_handler_still_in_flight(self) -> None:
        runtime = _in_memory_bus(attempts=1)
        gate = asyncio.Event()

        async def _slow(_ev: SampleOrderPlacedIntegrationEvent) -> None:
            await gate.wait()

        runtime.subscriptions.subscribe(SampleOrderPlacedIntegrationEvent, "slow.sub", "SlowHandler", _slow)
        await runtime.bus.start()
        try:
            publish = asyncio.create_task(
                runtime.bus.publish(
                    SampleOrderPlacedIntegrationEvent(id=uuid4(), occurred_on_utc=utc_now(), order_number="ORD-SLOW")
                )
            )
            await asyncio.sleep(0.02)
            self.assertFalse(await runtime.diagnostics.wait_for_idle(0.05))
            gate.set()
            await publish
            self.assertTrue(await runtime.diagnostics.wait_for_idle(2.0))
        finally:
            gate.set()
            await runtime.bus.stop()


class DeadLetterEndpointTests(unittest.IsolatedAsyncioTestCase):
    """The replay and redrive endpoints over a bus the test owns. They never touch the database."""

    def _client(self, transport: str) -> tuple[Any, Any]:
        import httpx

        from modular_monolith.api.main import create_app

        runtime = create_event_bus(
            EventBusConfig(
                transport=transport,
                options=EventBusOptions(max_delivery_attempts=1),
                rabbitmq=RabbitMqOptions(connection_string="amqp://guest:guest@127.0.0.1:1/"),
            )
        )
        with (
            patch.dict(os.environ, {"ASPNETCORE_ENVIRONMENT": "Development"}, clear=True),
            patch("modular_monolith.api.main.create_event_bus", return_value=runtime),
        ):
            app = create_app()

        async def _operator(_request: Any) -> AuthContext:
            permissions = frozenset({"system:read", "system:manage"})
            return AuthContext(user_id=uuid4(), identity_id="ops", email=None, permissions=permissions)

        app.state.auth_resolver = _operator
        return runtime, httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://test")

    async def test_a_replay_that_fails_again_is_a_conflict_and_memory_has_nothing_to_redrive(self) -> None:
        runtime, client = self._client("InMemory")
        broken = True

        async def _handler(_ev: SampleOrderPlacedIntegrationEvent) -> None:
            if broken:
                raise RuntimeError("boom")

        runtime.subscriptions.subscribe(SampleOrderPlacedIntegrationEvent, "test.dead-letter", "Handler", _handler)
        await runtime.bus.start()
        self.addAsyncCleanup(runtime.bus.stop)
        async with client:
            with self.assertLogs("modular_monolith.event_bus", level="ERROR"):
                with self.assertRaises(RuntimeError):
                    await runtime.bus.publish(_sample_event("ORD-DL"))
                listed = (await client.get("/api/system/event-bus/dead-letters")).json()
                replay = f"/api/system/event-bus/dead-letters/{listed[0]['id']}/replay"
                failed = await client.post(replay)
            self.assertEqual(409, failed.status_code)
            self.assertEqual("application/problem+json", failed.headers["content-type"])
            self.assertEqual("EventBus.ReplayFailed", failed.json()["title"])
            self.assertEqual("The handler failed again: boom", failed.json()["detail"])
            still_listed = (await client.get("/api/system/event-bus/dead-letters")).json()
            self.assertEqual([listed[0]["id"]], [d["id"] for d in still_listed])

            broken = False
            self.assertEqual(204, (await client.post(replay)).status_code)
            self.assertEqual([], (await client.get("/api/system/event-bus/dead-letters")).json())
            self.assertEqual(404, (await client.post(replay)).status_code)

            redriven = await client.post("/api/system/event-bus/subscriptions/test.dead-letter/redrive")
            self.assertEqual((200, {"moved": 0}), (redriven.status_code, redriven.json()))
            unknown = await client.post("/api/system/event-bus/subscriptions/unknown/redrive")
            self.assertEqual((404, "General.NotFound"), (unknown.status_code, unknown.json()["title"]))

    async def test_redrive_is_service_unavailable_while_the_broker_is_unreachable(self) -> None:
        runtime, client = self._client("RabbitMq")
        name = "test.offline"

        async def _handler(_ev: SampleOrderPlacedIntegrationEvent) -> None: ...

        runtime.subscriptions.subscribe(SampleOrderPlacedIntegrationEvent, name, "Handler", _handler)
        async with client:
            with self.assertLogs("modular_monolith.event_bus.rabbitmq", level="ERROR"):
                offline = await client.post(f"/api/system/event-bus/subscriptions/{name}/redrive")
            self.assertEqual(503, offline.status_code)
            self.assertEqual("application/problem+json", offline.headers["content-type"])
            self.assertEqual("General.ServiceUnavailable", offline.json()["title"])
            self.assertEqual("https://tools.ietf.org/html/rfc7231#section-6.6.4", offline.json()["type"])
            unknown = await client.post("/api/system/event-bus/subscriptions/unknown/redrive")
            self.assertEqual(404, unknown.status_code)
            subscriptions = (await client.get("/api/system/architecture")).json()["eventBus"]["subscriptions"]
            self.assertEqual({0}, {s["deadLetterQueueMessages"] for s in subscriptions})


class ReviewFixesTests(unittest.TestCase):
    """Exact money, column limits and the cancellation Shipments decides."""

    @staticmethod
    def _order(unit_price: Decimal, quantity: int = 1, recipient_name: str | None = None) -> Result[Order]:
        return Order.create(
            customer_id=uuid4(),
            customer_name="Ada Lovelace",
            customer_email="ada@example.com",
            shipping_street="1 Main",
            shipping_city="London",
            shipping_country="UK",
            shipping_postal_code="N1",
            currency="GBP",
            line_snapshots=[OrderLineSnapshot(uuid4(), "SKU-1", "Item", quantity, unit_price)],
            utc_now=utc_now(),
            recipient_name=recipient_name,
        )

    def test_exact_json_body_reads_numbers_from_their_text(self) -> None:
        from fastapi import Depends, FastAPI
        from fastapi.testclient import TestClient

        from modular_monolith.common.web import register_exception_handlers

        class PriceRequest(RequestModel):
            unitPrice: JsonDecimal = Decimal("0")

        app = FastAPI()
        register_exception_handlers(app)

        @app.post("/")
        async def read(body: PriceRequest = Depends(exact_json_body(PriceRequest))) -> ExactJSONResponse:
            return ExactJSONResponse({"price": body.unitPrice.quantize(Decimal("0.01")), "name": "x"})

        client = TestClient(app)
        for raw, expected in (("12.3450000000000001", b"12.35"), ("90071992547409.93", b"90071992547409.93")):
            response = client.post("/", content=f'{{"unitPrice":{raw}}}', headers={"Content-Type": "application/json"})
            self.assertEqual(200, response.status_code)
            self.assertEqual(b'{"price":' + expected + b',"name":"x"}', response.content)
        nested = "[" * 2000 + "]" * 2000
        for bad in ('{"unitPrice":"12.34"}', "{bad", "", nested, '{"unitPrice":1e99999999999999999999}'):
            response = client.post("/", content=bad, headers={"Content-Type": "application/json"})
            self.assertEqual(400, response.status_code)
            self.assertEqual("Request.InvalidJson", response.json()["errors"][0]["code"])

    def test_exact_json_response_never_turns_a_string_into_a_number(self) -> None:
        body = ExactJSONResponse({"name": "\u0000abc:12", "amount": Decimal("1.50")}).body
        self.assertEqual(b'{"name":"\\u0000abc:12","amount":1.50}', body)

    def test_amount_beyond_the_column_is_refused(self) -> None:
        too_large = self._order(Decimal("5000000000000000"), 2)
        self.assertTrue(too_large.is_failure)
        self.assertEqual("Orders.AmountTooLarge", too_large.error.code)
        self.assertTrue(self._order(Decimal("9999999999999999.99")).is_success)

    def test_the_order_placed_event_names_the_buyer_and_the_recipient(self) -> None:
        from unittest.mock import AsyncMock

        for recipient, expected in ((" Grace Hopper ", "Grace Hopper"), ("  ", "Ada Lovelace")):
            with self.subTest(recipient=recipient):
                bus = _RecordingEventBus()
                order = self._order(Decimal("10"), recipient_name=recipient).value
                asyncio.run(OrderPlacedDomainEventHandler(bus).handle(order.domain_events[0]))  # type: ignore[arg-type]
                event = encode(bus.events[0])
                self.assertEqual(("Ada Lovelace", expected), (event["customerName"], event["recipientName"]))

                reserve = AsyncMock(return_value=Result.success())
                handler = InvOrderPlacedHandler(SimpleNamespace(handle=reserve))  # type: ignore[arg-type]
                asyncio.run(handler.handle(decode(OrderPlacedIntegrationEvent, event)))
                self.assertEqual(expected, reserve.await_args.args[0].recipient_name)

                # An event written without the field still reserves, for the buyer.
                del event["recipientName"]
                asyncio.run(handler.handle(decode(OrderPlacedIntegrationEvent, event)))
                self.assertEqual("Ada Lovelace", reserve.await_args.args[0].recipient_name)

    def test_purchase_order_times_are_utc_and_end_in_z(self) -> None:
        from unittest.mock import AsyncMock

        from fastapi import APIRouter, FastAPI
        from fastapi.testclient import TestClient

        from modular_monolith.modules.inventory.features.get_purchase_orders import (
            ListPurchaseOrdersHandler,
            register_list_purchase_orders,
        )
        from modular_monolith.modules.inventory.features.permissions import INVENTORY_MODIFY

        created = datetime(2026, 1, 2, 5, 4, 5, tzinfo=timezone(timedelta(hours=2)))
        row = {
            "id": uuid4(),
            "productId": uuid4(),
            "sku": "SKU-1",
            "productName": "Item",
            "supplier": "Acme",
            "orderedQuantity": 5,
            "receivedQuantity": 0,
            "status": "Pending",
            "createdAtUtc": created,
            "updatedAtUtc": created.astimezone(UTC),
        }
        router = APIRouter()
        db = SimpleNamespace(fetch_page=AsyncMock(return_value=(1, [row])))
        register_list_purchase_orders(router, ListPurchaseOrdersHandler(db).handle)  # type: ignore[arg-type]
        app = FastAPI()
        app.include_router(router)
        auth = AuthContext(uuid4(), "id", "a@example.com", frozenset({INVENTORY_MODIFY}))
        app.state.auth_resolver = AsyncMock(return_value=auth)
        item = TestClient(app).get("/api/inventory/purchase-orders").json()["items"][0]
        self.assertEqual("2026-01-02T03:04:05Z", item["createdAtUtc"])
        self.assertEqual("2026-01-02T03:04:05Z", item["updatedAtUtc"])

    def test_cancel_waits_for_shipments(self) -> None:
        order = self._order(Decimal("10")).value
        order.clear_domain_events()
        now = utc_now()
        self.assertTrue(order.cancel("changed my mind", now).is_success)
        self.assertEqual(OrderStatus.CANCELLATION_PENDING, order.status)
        self.assertEqual(1, len(order.domain_events))
        order.clear_domain_events()
        self.assertTrue(order.cancel("again", now).is_success)
        self.assertEqual((), order.domain_events)
        order.confirm_stock(now)
        order.reject_no_stock("late", now)
        self.assertEqual(OrderStatus.CANCELLATION_PENDING, order.status)
        order.confirm_cancellation(now)
        self.assertEqual(OrderStatus.CANCELLED, order.status)

        for refuse in (
            lambda o: o.mark_fulfilment_started(now),
            lambda o: o.mark_shipped("DHL", "TRK-1", now),
            lambda o: o.mark_delivered(now),
        ):
            refused = self._order(Decimal("10")).value
            refused.cancel("changed my mind", now)
            refuse(refused)
            self.assertNotIn(refused.status, (OrderStatus.CANCELLATION_PENDING, OrderStatus.CANCELLED))
            self.assertIsNone(refused.cancellation_reason)
            refused.confirm_cancellation(now)
            self.assertNotEqual(OrderStatus.CANCELLED, refused.status)

    def test_shipments_accepts_a_cancellation_only_before_picking(self) -> None:
        now = utc_now()
        accepted = OrderCancellation.decide(uuid4(), "ORD-1", None, now)
        assert accepted is not None
        self.assertEqual(["OrderCancellationAcceptedDomainEvent"], [type(e).__name__ for e in accepted.domain_events])

        pending = Shipment.create(uuid4(), "ORD-1", "A", "S", "C", "US", "1", [], now)
        self.assertIsNotNone(OrderCancellation.decide(pending.order_id, "ORD-1", pending, now))
        self.assertEqual(ShipmentStatus.CANCELLED, pending.status)

        picking = Shipment.create(uuid4(), "ORD-2", "A", "S", "C", "US", "1", [], now)
        self.assertTrue(picking.start_picking(now).is_success)
        self.assertIsNone(OrderCancellation.decide(picking.order_id, "ORD-2", picking, now))
        self.assertEqual(ShipmentStatus.PICKING, picking.status)


class ModuleRequestRulesTests(unittest.IsolatedAsyncioTestCase):
    async def test_a_field_reports_its_length_before_its_format(self) -> None:
        from modular_monolith.modules.users.features.register_user import (
            RegisterUserCommand,
            RegisterUserCommandHandler,
        )

        handler = RegisterUserCommandHandler(None, utc_now, None)  # type: ignore[arg-type]
        res = await handler.handle(RegisterUserCommand("a" * 300, "LongEnough1!", "Ada", "Lovelace"))
        assert isinstance(res.error, ValidationError)
        self.assertEqual(["Email.MaxLength"], [e.code for e in res.error.errors])

    def test_formats_are_checked_on_the_text_as_sent(self) -> None:
        pattern = re.compile(r"^[a-z-]+$")
        for value in (" ab ", "ab\n"):
            self.assertIsNotNone(Validator().matches("Slug", value, pattern).build_error(), value)
        for email, valid in (("ops@localhost", True), ("@example.com", False), ("ops@", False), ("a@b@c", False)):
            self.assertEqual(valid, Validator().email("Email", email).build_error() is None, email)

    def test_unit_price_limits_apply_after_rounding_to_cents(self) -> None:
        from modular_monolith.modules.catalog.features.validation import check_unit_price

        for price, code in (
            ("9999999999999999.991", None),
            ("9999999999999999.996", "UnitPrice.LessThanOrEqual"),
            ("1e999", "UnitPrice.LessThanOrEqual"),
            ("0.001", "UnitPrice.GreaterThan"),
            ("-1", "UnitPrice.GreaterThan"),
        ):
            err = check_unit_price(Validator(), Decimal(price)).build_error()
            self.assertEqual([code] if code else [], [e.code for e in err.errors] if err else [], price)

    def test_order_placed_names_the_customer_and_the_recipient(self) -> None:
        line = OrderLineSnapshot(uuid4(), "SKU-1", "Item", 1, Decimal("1.00"))
        for recipient, expected in (("Warehouse Dock 4", "Warehouse Dock 4"), (None, "Ada Lovelace")):
            order = Order.create(
                uuid4(), "Ada Lovelace", "ada@example.com", "Street", "City", "Country", "1000", "USD", [line],
                utc_now(), recipient_name=recipient,
            ).value  # fmt: skip
            event = order.domain_events[0]
            self.assertEqual(("Ada Lovelace", expected), (event.customer_name, event.recipient_name))

    def test_an_unreadable_price_from_an_anonymous_caller_is_401(self) -> None:
        from unittest.mock import AsyncMock

        from fastapi import APIRouter, FastAPI
        from fastapi.testclient import TestClient

        from modular_monolith.common.web import register_exception_handlers
        from modular_monolith.modules.catalog.features.update_product_price import (
            register_update_product_price_endpoint,
        )

        async def anonymous(_request: object) -> None:
            return None

        app, router = FastAPI(), APIRouter()
        app.state.auth_resolver = anonymous
        register_exception_handlers(app)
        register_update_product_price_endpoint(router, AsyncMock())
        app.include_router(router)
        response = TestClient(app).put(f"/api/catalog/products/{uuid4()}/price", json={"unitPrice": "x"})
        self.assertEqual(401, response.status_code)


if __name__ == "__main__":
    unittest.main()
