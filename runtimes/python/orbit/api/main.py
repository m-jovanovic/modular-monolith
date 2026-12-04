from __future__ import annotations

import asyncio
import hashlib
import time
from collections.abc import AsyncIterator, Awaitable, Callable
from contextlib import asynccontextmanager
from dataclasses import dataclass
from decimal import Decimal
from typing import Any
from uuid import UUID

from fastapi import Depends, FastAPI, Request, Response
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import JSONResponse

from orbit.common.application import (
    AuthContext,
    ExternalIdentityInfo,
    SystemClock,
    trace_span,
)
from orbit.common.domain import Error
from orbit.common.event_bus import ChannelEventBus, TopicSubscriptionRegistry
from orbit.common.infrastructure import (
    Hs512JwtProvider,
    InMemoryCacheService,
    ModuleDatabase,
    OidcJwtVerifier,
    OrbitSettings,
    OtlpHttpSpanExporter,
    PostgresQueryExecutor,
    check_schemas_readiness,
    create_async_pool,
    verify_zero_public_schema_tables,
)
from orbit.common.presentation import (
    format_utc,
    no_content_response,
    problem_response,
    register_exception_handlers,
    require_permission,
)
from orbit.modules.catalog.application import (
    CatalogApplication,
    CreateCategoryCommand,
    CreateProductCommand,
)
from orbit.modules.catalog.infrastructure import apply_catalog_migrations, build_catalog_module
from orbit.modules.catalog.presentation import create_catalog_router
from orbit.modules.inventory.infrastructure import (
    apply_inventory_migrations,
    build_inventory_module,
)
from orbit.modules.inventory.presentation import create_inventory_router
from orbit.modules.orders.infrastructure import apply_orders_migrations, build_orders_module
from orbit.modules.orders.presentation import create_orders_router
from orbit.modules.shipments.infrastructure import (
    apply_shipments_migrations,
    build_shipments_module,
)
from orbit.modules.shipments.presentation import create_shipments_router
from orbit.modules.users.application import RegisterUserCommand, UsersApplication
from orbit.modules.users.infrastructure import (
    UsersPermissionService,
    apply_users_migrations,
    build_users_module,
)
from orbit.modules.users.presentation import create_users_router

REQUIRED_SCHEMAS: tuple[str, ...] = ("users", "catalog", "inventory", "orders", "shipments")
OTEL_SIGNALS: list[str] = ["Traces", "Metrics", "Logs"]


@dataclass(frozen=True)
class DemoPersonaDescriptor:
    label: str
    role: str
    email: str
    password: str
    first_name: str
    last_name: str
    summary: str


DEMO_PERSONAS: tuple[DemoPersonaDescriptor, ...] = (
    DemoPersonaDescriptor(
        label="Platform Admin",
        role="Admin",
        email="admin@orbit.io",
        password="Orbit!Admin123",
        first_name="Elena",
        last_name="Vance",
        summary="Full access across Users, Catalog, Inventory, Orders, Shipments, and System telemetry.",
    ),
    DemoPersonaDescriptor(
        label="Catalog Manager",
        role="CatalogManager",
        email="catalog@orbit.io",
        password="Orbit!Catalog123",
        first_name="Marcus",
        last_name="Chen",
        summary="Manages categories, SKUs, pricing, and product lifecycle transitions.",
    ),
    DemoPersonaDescriptor(
        label="Warehouse Operator",
        role="WarehouseOperator",
        email="warehouse@orbit.io",
        password="Orbit!Warehouse123",
        first_name="Sora",
        last_name="Takahashi",
        summary="Manages warehouse stock, restocks, picking, packing, carrier dispatch, and delivery.",
    ),
    DemoPersonaDescriptor(
        label="B2B Buyer",
        role="Customer",
        email="buyer@orbit.io",
        password="Orbit!Buyer123",
        first_name="Liam",
        last_name="O'Connor",
        summary="Browses active SKUs, submits purchase orders, and tracks or cancels orders.",
    ),
)


async def _seed_demo_workspace(
    users_app: UsersApplication,
    catalog_app: CatalogApplication,
) -> None:
    for persona in DEMO_PERSONAS:
        await users_app.register_user(
            RegisterUserCommand(
                email=persona.email,
                password=persona.password,
                first_name=persona.first_name,
                last_name=persona.last_name,
                role_name=persona.role,
            )
        )

    existing_cats = await catalog_app.get_categories()
    if existing_cats.is_success and len(existing_cats.value) > 0:
        return

    compute_cat = await catalog_app.create_category(
        CreateCategoryCommand(
            slug="compute-nodes",
            name="Compute & Rack Nodes",
            description="High-density rack servers and AI inference blade units.",
        )
    )
    network_cat = await catalog_app.create_category(
        CreateCategoryCommand(
            slug="optical-networking",
            name="Optical Networking",
            description="Top-of-rack switches, transceivers, and low-latency interconnects.",
        )
    )
    edge_cat = await catalog_app.create_category(
        CreateCategoryCommand(
            slug="industrial-edge",
            name="Industrial Edge Gateways",
            description="Ruggedized telemetry gateways and DIN-rail sensor controllers.",
        )
    )

    if compute_cat.is_success:
        await catalog_app.create_product(
            CreateProductCommand(
                category_id=compute_cat.value,
                sku="SRV-BLADE-X2",
                name="Orbit Blade Server X2 (64-Core)",
                description="Dual-socket 2U rackmount compute node with redundant NVMe bays.",
                unit_price=Decimal("4250.00"),
                currency="USD",
                weight_grams=14800,
                initial_stock_quantity=18,
                reorder_threshold=5,
                publish_immediately=True,
            )
        )
        await catalog_app.create_product(
            CreateProductCommand(
                category_id=compute_cat.value,
                sku="GPU-MOD-H200",
                name="Tensor Accelerator Module 141GB",
                description="High-bandwidth PCIe Gen5 inference accelerator card — scarce allocation.",
                unit_price=Decimal("8900.00"),
                currency="USD",
                weight_grams=3200,
                initial_stock_quantity=2,
                reorder_threshold=3,
                publish_immediately=True,
            )
        )

    if network_cat.is_success:
        await catalog_app.create_product(
            CreateProductCommand(
                category_id=network_cat.value,
                sku="SW-TOR-400G",
                name="32-Port 400GbE Top-of-Rack Switch",
                description="Non-blocking L2/L3 spine-leaf optical switch with redundant PSUs.",
                unit_price=Decimal("6100.00"),
                currency="USD",
                weight_grams=9400,
                initial_stock_quantity=12,
                reorder_threshold=4,
                publish_immediately=True,
            )
        )
        await catalog_app.create_product(
            CreateProductCommand(
                category_id=network_cat.value,
                sku="OPT-QSFP-DD",
                name="400G QSFP-DD Optical Transceiver",
                description="Single-mode 2km optical transceiver module for data center fabrics.",
                unit_price=Decimal("390.00"),
                currency="USD",
                weight_grams=180,
                initial_stock_quantity=60,
                reorder_threshold=15,
                publish_immediately=True,
            )
        )

    if edge_cat.is_success:
        await catalog_app.create_product(
            CreateProductCommand(
                category_id=edge_cat.value,
                sku="EDG-GW-PRO",
                name="Rugged Industrial Telemetry Gateway",
                description="IP67 fanless edge controller with dual LTE/5G uplink and Modbus/OPC-UA.",
                unit_price=Decimal("1150.00"),
                currency="USD",
                weight_grams=2100,
                initial_stock_quantity=24,
                reorder_threshold=6,
                publish_immediately=True,
            )
        )
        await catalog_app.create_product(
            CreateProductCommand(
                category_id=edge_cat.value,
                sku="EDG-NPU-MINI",
                name="Compact Vision Edge Unit (Draft)",
                description="Next-generation DIN-rail optical inspection unit awaiting final QA sign-off.",
                unit_price=Decimal("780.00"),
                currency="USD",
                weight_grams=950,
                initial_stock_quantity=15,
                reorder_threshold=5,
                publish_immediately=False,
            )
        )


async def _wait_for_seed_drain(
    query_executor: PostgresQueryExecutor,
    module_dbs: list[ModuleDatabase],
    event_bus: ChannelEventBus,
    timeout_seconds: float = 5.0,
) -> None:
    pending_sql = """
        SELECT
            (SELECT COUNT(*) FROM users.outbox_messages WHERE processed_on_utc IS NULL OR error IS NOT NULL) +
            (SELECT COUNT(*) FROM catalog.outbox_messages WHERE processed_on_utc IS NULL OR error IS NOT NULL) +
            (SELECT COUNT(*) FROM inventory.outbox_messages WHERE processed_on_utc IS NULL OR error IS NOT NULL) +
            (SELECT COUNT(*) FROM orders.outbox_messages WHERE processed_on_utc IS NULL OR error IS NOT NULL) +
            (SELECT COUNT(*) FROM shipments.outbox_messages WHERE processed_on_utc IS NULL OR error IS NOT NULL)
        AS pending
    """
    deadline = time.monotonic() + timeout_seconds
    while time.monotonic() < deadline:
        pending = int(await query_executor.fetch_val(pending_sql) or 0)
        bus_idle = await event_bus.wait_for_idle(0.2)
        if pending == 0 and bus_idle and not any(m.is_outbox_busy for m in module_dbs):
            return
        await asyncio.sleep(0.05)


def _build_auth_resolver(
    settings: OrbitSettings,
    jwt_provider: Hs512JwtProvider,
    oidc_verifier: OidcJwtVerifier | None,
    permission_service: UsersPermissionService,
) -> Callable[[Request], Awaitable[AuthContext | None]]:
    async def _resolve(request: Request) -> AuthContext | None:
        raw_header = request.headers.get("authorization")
        if not raw_header or not raw_header.lower().startswith("bearer "):
            return None
        token = raw_header[7:].strip()
        if not token:
            return None

        if settings.is_oidc_mode:
            if oidc_verifier is None:
                return None
            payload = await asyncio.to_thread(oidc_verifier.verify_token, token)
        else:
            payload = jwt_provider.verify_token(token)
        if payload is None:
            return None

        raw_identity = str(payload.get("identity_id") or payload.get("sub") or payload.get("oid") or "").strip()
        if settings.is_oidc_mode:
            issuer, subject = payload.get("iss"), payload.get("sub")
            if not isinstance(issuer, str) or not issuer.strip() or not isinstance(subject, str) or not subject.strip():
                return None
            raw_identity = "oidc:" + hashlib.sha256((issuer + "\0" + subject).encode()).hexdigest()
        if not raw_identity:
            return None

        email = str(payload.get("email") or payload.get("preferred_username") or "").strip() or None

        if settings.is_oidc_mode and settings.oidc_auto_provision_users:
            resolved_email = email or f"{raw_identity.removeprefix('oidc:')}@external.idp.local"
            first_name = str(payload.get("given_name") or "").strip()
            last_name = str(payload.get("family_name") or "").strip()
            if not first_name:
                full_name = str(payload.get("name") or "").strip()
                if full_name:
                    parts = full_name.split(" ", 1)
                    first_name = parts[0]
                    last_name = last_name or (parts[1] if len(parts) > 1 else "User")
                else:
                    first_name = resolved_email.split("@")[0]
                    last_name = last_name or "User"

            perms_res = await permission_service.get_or_provision_external_user(
                ExternalIdentityInfo(
                    identity_id=raw_identity,
                    email=resolved_email.lower(),
                    first_name=first_name,
                    last_name=last_name or "User",
                )
            )
        else:
            perms_res = await permission_service.get_user_permissions(raw_identity)

        if perms_res.is_failure:
            return None

        return AuthContext(
            user_id=perms_res.value.user_id,
            identity_id=raw_identity,
            email=email,
            permissions=perms_res.value.permissions,
        )

    return _resolve


def create_app(settings: OrbitSettings | None = None) -> FastAPI:
    cfg = settings or OrbitSettings.from_env()
    pool = create_async_pool(cfg.database_dsn)
    query_executor = PostgresQueryExecutor(pool)
    clock = SystemClock()
    cache = InMemoryCacheService()
    jwt_provider = Hs512JwtProvider(
        issuer=cfg.jwt_issuer,
        audience=cfg.jwt_audience,
        secret_key=cfg.jwt_secret_key,
        expiration_minutes=cfg.jwt_expiration_minutes,
    )
    oidc_verifier = (
        OidcJwtVerifier(
            authority=cfg.oidc_authority or "",
            audience=cfg.oidc_audience,
            require_https_metadata=cfg.oidc_require_https_metadata,
            metadata_address=cfg.oidc_metadata_address,
        )
        if cfg.is_oidc_mode
        else None
    )
    otlp_exporter = OtlpHttpSpanExporter(cfg.otel_service_name, cfg.otlp_http_endpoint)

    registry = TopicSubscriptionRegistry()
    event_bus = ChannelEventBus(
        registry=registry,
        channel_capacity=cfg.event_bus_channel_capacity,
        max_delivery_attempts=cfg.event_bus_max_delivery_attempts,
        initial_retry_delay_ms=cfg.event_bus_initial_retry_delay_ms,
    )

    users_app, users_db, permission_service = build_users_module(
        pool, query_executor, event_bus, cache, clock, cfg, jwt_provider
    )
    catalog_app, catalog_db, catalog_public_api = build_catalog_module(
        pool, query_executor, event_bus, clock
    )
    inventory_app, inventory_db = build_inventory_module(
        pool, query_executor, event_bus, registry, clock
    )
    orders_app, orders_db = build_orders_module(
        pool, query_executor, catalog_public_api, event_bus, registry, clock
    )
    shipments_app, shipments_db = build_shipments_module(
        pool, query_executor, event_bus, registry, clock
    )

    module_dbs: list[ModuleDatabase] = [users_db, catalog_db, inventory_db, orders_db, shipments_db]

    @asynccontextmanager
    async def _lifespan(_app: FastAPI) -> AsyncIterator[None]:
        await pool.open(wait=True)
        await otlp_exporter.start()

        if cfg.apply_migrations_on_startup:
            await apply_users_migrations(pool)
            await apply_catalog_migrations(pool)
            await apply_inventory_migrations(pool)
            await apply_orders_migrations(pool)
            await apply_shipments_migrations(pool)
            await verify_zero_public_schema_tables(pool)

        await event_bus.start()
        for mdb in module_dbs:
            await mdb.start_outbox()

        if cfg.seed_demo_data:
            await _seed_demo_workspace(users_app, catalog_app)
            await _wait_for_seed_drain(query_executor, module_dbs, event_bus)

        try:
            yield
        finally:
            for mdb in module_dbs:
                await mdb.stop_outbox()
            await event_bus.stop()
            await otlp_exporter.stop()
            await pool.close()

    app = FastAPI(
        title="Orbit Modular Monolith",
        version="1.0.0",
        openapi_url="/openapi/v1.json",
        lifespan=_lifespan,
    )
    app.state.auth_resolver = _build_auth_resolver(cfg, jwt_provider, oidc_verifier, permission_service)

    register_exception_handlers(app)

    app.add_middleware(
        CORSMiddleware,
        allow_origins=cfg.cors_allowed_origins,
        allow_credentials=True,
        allow_methods=["GET", "POST", "PUT", "DELETE", "OPTIONS"],
        allow_headers=["*"],
    )

    @app.middleware("http")
    async def _w3c_tracing_middleware(
        request: Request,
        call_next: Callable[[Request], Awaitable[Response]],
    ) -> Response:
        incoming_tp = request.headers.get("traceparent")
        with trace_span(
            f"{request.method} {request.url.path}",
            kind=2,
            parent_traceparent=incoming_tp,
            attributes={
                "http.request.method": request.method,
                "url.path": request.url.path,
            },
        ) as span_ctx:
            response = await call_next(request)
            response.headers["traceparent"] = span_ctx.to_traceparent()
            return response

    # System Endpoints (6 total including /openapi/v1.json)
    @app.get("/health", tags=["System"])
    async def get_health() -> dict[str, Any]:
        return {"status": "Healthy", "totalDurationMs": 0.05, "checks": []}

    @app.get("/ready", tags=["System"])
    async def get_ready() -> JSONResponse:
        healthy, total_ms, checks = await check_schemas_readiness(pool, REQUIRED_SCHEMAS)
        return JSONResponse(
            status_code=200 if healthy else 503,
            content={
                "status": "Healthy" if healthy else "Unhealthy",
                "totalDurationMs": total_ms,
                "checks": checks,
            },
        )

    @app.get("/api/system/architecture", tags=["System"])
    async def get_architecture() -> dict[str, Any]:
        snap = event_bus.get_snapshot()
        modules_info = sorted(
            (
                {
                    "moduleName": m.module_name,
                    "schemaName": m.schema_name,
                    "dbContext": m.db_context_name,
                }
                for m in module_dbs
            ),
            key=lambda x: x["moduleName"],
        )
        return {
            "service": "Orbit Modular Monolith",
            "runtime": "Python 3.15 (FastAPI + psycopg3)",
            "databaseEngine": "PostgreSQL 18 (Schema-per-Module)",
            "messagingTransport": "asyncio.Queue Bounded Topic Pub/Sub + Transactional Outbox/Inbox",
            "authentication": {
                "mode": cfg.auth_mode,
                "authorizationModel": "In-App RBAC",
                "oidcAuthority": cfg.oidc_authority if cfg.is_oidc_mode else None,
            },
            "openTelemetry": {
                "otlpExporterEnabled": bool(cfg.otlp_endpoint),
                "otlpEndpoint": cfg.otlp_endpoint,
                "signals": OTEL_SIGNALS,
            },
            "modules": modules_info,
            "eventBus": {
                "totalPublished": snap.total_published,
                "totalDelivered": snap.total_delivered,
                "totalRetried": snap.total_retried,
                "totalDeadLettered": snap.total_dead_lettered,
                "activeInFlight": snap.active_in_flight,
                "subscriptions": [
                    {
                        "topicName": s.topic_name,
                        "eventTypeName": s.event_type_name,
                        "subscriptionName": s.subscription_name,
                        "handlerTypeName": s.handler_type_name,
                        "pendingMessages": s.pending_messages,
                        "deliveredCount": s.delivered_count,
                        "retriedCount": s.retried_count,
                        "deadLetteredCount": s.dead_lettered_count,
                    }
                    for s in snap.subscriptions
                ],
                "deadLetters": [
                    {
                        "id": str(d.id),
                        "eventId": str(d.event_id),
                        "topicName": d.topic_name,
                        "subscriptionName": d.subscription_name,
                        "errorMessage": d.error_message,
                        "attempts": d.attempts,
                        "failedAtUtc": format_utc(d.failed_at_utc),
                    }
                    for d in snap.dead_letters
                ],
            },
        }

    if cfg.seed_demo_data:
        @app.get("/api/system/demo-personas", tags=["System"])
        async def get_demo_personas() -> list[dict[str, str]]:
            return [
                {
                    "label": p.label,
                    "role": p.role,
                    "email": p.email,
                    "password": p.password,
                    "firstName": p.first_name,
                    "lastName": p.last_name,
                    "summary": p.summary,
                }
                for p in DEMO_PERSONAS
            ]

    @app.post("/api/system/event-bus/dead-letters/{dead_letter_id}/replay", status_code=204, tags=["System"])
    async def replay_dead_letter(
        dead_letter_id: UUID,
        _auth: AuthContext = Depends(require_permission("system:read")),
    ) -> Response:
        replayed = await event_bus.replay_dead_letter(dead_letter_id)
        if not replayed:
            return problem_response(
                Error.not_found("EventBus.DeadLetterNotFound", f"Dead-letter '{dead_letter_id}' was not found.")
            )
        return no_content_response()

    app.include_router(create_users_router(users_app))
    app.include_router(create_catalog_router(catalog_app))
    app.include_router(create_inventory_router(inventory_app))
    app.include_router(create_orders_router(orders_app))
    app.include_router(create_shipments_router(shipments_app))

    return app


def run() -> None:
    import uvicorn

    cfg = OrbitSettings.from_env()
    uvicorn.run(create_app(cfg), host="0.0.0.0", port=cfg.port, log_level="info")


if __name__ == "__main__":
    run()
