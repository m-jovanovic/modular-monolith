from __future__ import annotations

import asyncio
import hashlib
import hmac
import json
import logging
import os
import secrets
import time
import urllib.request
from collections.abc import AsyncIterator, Awaitable, Callable, Sequence
from contextlib import asynccontextmanager, suppress
from contextvars import ContextVar
from dataclasses import dataclass, field
from typing import Any
from uuid import UUID, uuid4

import jwt
from argon2 import PasswordHasher as Argon2LibraryHasher
from argon2.exceptions import InvalidHashError, VerificationError, VerifyMismatchError
from argon2.low_level import Type as Argon2Type
from argon2.low_level import hash_secret as argon2_hash_secret

from modular_monolith.common.application import (
    IntegrationEvent,
    SpanRecord,
    current_traceparent,
    outbox_delivery,
    set_span_sink,
    trace_span,
)
from modular_monolith.common.domain import DomainEvent, Entity, utc_now

logger = logging.getLogger("modular_monolith.infrastructure")


def _env(*names: str) -> str | None:
    for name in names:
        val = os.getenv(name)
        if val:
            return val
    return None


def _parse_bool(raw: str | None, default: bool) -> bool:
    if raw is None or not raw.strip():
        return default
    return raw.strip().lower() in ("1", "true", "yes", "on")


def _parse_int(raw: str | None, default: int) -> int:
    if raw is None or not raw.strip():
        return default
    try:
        return int(raw.strip())
    except ValueError:
        return default


def parse_database_dsn(database_url: str | None, ado_connection_string: str | None) -> str:
    if database_url and database_url.strip():
        return database_url.strip()

    if ado_connection_string and ado_connection_string.strip():
        raw = ado_connection_string.strip()
        if raw.startswith(("postgres://", "postgresql://")):
            return raw

        kv_map: dict[str, str] = {}
        for part in raw.split(";"):
            segment = part.strip()
            if not segment or "=" not in segment:
                continue
            k, v = segment.split("=", 1)
            key = k.strip().lower()
            val = v.strip()
            if key in ("host", "server", "data source"):
                kv_map["host"] = val
            elif key == "port":
                kv_map["port"] = val
            elif key in ("database", "initial catalog"):
                kv_map["dbname"] = val
            elif key in ("username", "user id", "user", "uid"):
                kv_map["user"] = val
            elif key in ("password", "pwd"):
                kv_map["password"] = val
            elif key in ("ssl mode", "sslmode"):
                mode = val.lower()
                if mode == "verifyca":
                    mode = "verify-ca"
                elif mode == "verifyfull":
                    mode = "verify-full"
                kv_map["sslmode"] = mode

        if kv_map:
            escaped_parts: list[str] = []
            for k, v in kv_map.items():
                escaped = v.replace("\\", "\\\\").replace("'", "\\'")
                escaped_parts.append(f"{k}='{escaped}'")
            return " ".join(escaped_parts)

    return "postgresql://modular_monolith:modular_monolith_dev_password@localhost:5432/modular_monolith"


def is_known_insecure_jwt_secret(secret: str) -> bool:
    normalized = secret.strip().lower()
    return (
        not normalized
        or normalized.startswith("modular-monolith-local-development-jwt-signing-key")
        or normalized.startswith("replace-with-")
        or "change-in-production" in normalized
    )


@dataclass(frozen=True)
class AppSettings:
    port: int
    database_dsn: str
    apply_migrations_on_startup: bool
    seed_demo_data: bool
    auth_mode: str
    oidc_authority: str | None
    oidc_audience: str | None
    oidc_auto_provision_users: bool
    jwt_issuer: str
    jwt_audience: str
    jwt_secret_key: str
    jwt_expiration_minutes: int
    event_bus_channel_capacity: int
    event_bus_max_delivery_attempts: int
    event_bus_initial_retry_delay_ms: int
    cors_allowed_origins: list[str]
    otel_service_name: str
    otlp_endpoint: str | None
    otlp_http_endpoint: str | None
    oidc_require_https_metadata: bool = True
    oidc_metadata_address: str | None = None

    @property
    def is_oidc_mode(self) -> bool:
        return self.auth_mode.lower() == "oidc"

    @staticmethod
    def from_env() -> AppSettings:
        raw_port = os.getenv("PORT") or os.getenv("ASPNETCORE_HTTP_PORTS") or "8080"
        if ":" in raw_port:
            raw_port = raw_port.rsplit(":", 1)[-1]
        port = _parse_int(raw_port.split(";")[0], 8080)

        dsn = parse_database_dsn(
            _env("DATABASE_URL"),
            _env("ConnectionStrings__Database"),
        )
        apply_migrations = _parse_bool(
            _env("Database__ApplyMigrationsOnStartup", "DATABASE_APPLY_MIGRATIONS"),
            True,
        )
        seed_demo = _parse_bool(
            _env("Database__SeedDemoData", "DATABASE_SEED_DEMO_DATA"),
            True,
        )
        auth_mode = (_env("Authentication__Mode", "AUTH_MODE") or "LocalJwt").strip()
        oidc_authority = (_env("Authentication__Oidc__Authority", "AUTH_OIDC_AUTHORITY") or "").strip() or None
        oidc_audience = (_env("Authentication__Oidc__Audience", "AUTH_OIDC_AUDIENCE") or "").strip() or None
        oidc_metadata_address = (
            _env("Authentication__Oidc__MetadataAddress", "AUTH_OIDC_METADATA_ADDRESS") or ""
        ).strip() or None
        oidc_require_https = _parse_bool(
            _env("Authentication__Oidc__RequireHttpsMetadata", "AUTH_OIDC_REQUIRE_HTTPS"),
            True,
        )
        oidc_auto_provision = _parse_bool(
            _env("Authentication__Oidc__AutoProvisionUsers", "AUTH_OIDC_AUTO_PROVISION_USERS"),
            True,
        )

        env_name = (_env("ASPNETCORE_ENVIRONMENT", "APP_ENV", "PYTHON_ENV") or "").strip().lower()
        is_dev = env_name == "development"

        jwt_issuer = (_env("Jwt__Issuer", "JWT_ISSUER") or "modular-monolith-api").strip()
        jwt_audience = (_env("Jwt__Audience", "JWT_AUDIENCE") or "modular-monolith-web").strip()
        configured_secret = (_env("Jwt__SecretKey", "JWT_SECRET_KEY") or "").strip()
        if configured_secret:
            jwt_secret = configured_secret
        elif is_dev:
            jwt_secret = "modular-monolith-local-development-jwt-signing-key-do-not-use-in-production-64b!"
        else:
            jwt_secret = ""

        if auth_mode.lower() not in {"oidc", "localjwt"}:
            raise ValueError("Authentication__Mode must be LocalJwt or Oidc.")
        if auth_mode.lower() != "oidc":
            if len(jwt_secret.encode("utf-8")) < 64:
                raise ValueError("Jwt__SecretKey must be at least 64 bytes for HS512 in LocalJwt mode.")
            if not is_dev and is_known_insecure_jwt_secret(jwt_secret):
                raise ValueError("Jwt__SecretKey cannot use a development or placeholder secret outside Development.")
        elif not oidc_authority:
            raise ValueError("Authentication__Oidc__Authority must be configured in Oidc mode.")

        elif not oidc_audience:
            raise ValueError("Authentication__Oidc__Audience must be configured in Oidc mode.")

        jwt_exp = _parse_int(
            _env("Jwt__ExpirationInMinutes", "JWT_EXPIRATION_MINUTES"),
            480,
        )

        bus_cap = max(16, _parse_int(_env("EventBus__ChannelCapacity"), 1024))
        bus_attempts = max(1, _parse_int(_env("EventBus__MaxDeliveryAttempts"), 3))
        bus_delay = max(1, _parse_int(_env("EventBus__InitialRetryDelayMs"), 75))

        cors_origins: list[str] = []
        for idx in range(10):
            origin = os.getenv(f"Cors__AllowedOrigins__{idx}")
            if origin and origin.strip():
                cors_origins.append(origin.strip())
        if not cors_origins:
            cors_origins = [
                "http://localhost:3000",
                "http://127.0.0.1:3000",
                "http://localhost:5173",
                "http://127.0.0.1:5173",
            ]

        otel_service = (os.getenv("OTEL_SERVICE_NAME") or "ModularMonolith.Api").strip()
        raw_otlp = (os.getenv("OTEL_EXPORTER_OTLP_ENDPOINT") or "").strip() or None
        raw_otlp_http = (os.getenv("OTEL_EXPORTER_OTLP_HTTP_ENDPOINT") or "").strip() or None
        protocol = (os.getenv("OTEL_EXPORTER_OTLP_PROTOCOL") or "").strip().lower()
        resolved_http = raw_otlp_http
        if not resolved_http and raw_otlp and protocol != "grpc":
            resolved_http = raw_otlp

        return AppSettings(
            port=port,
            database_dsn=dsn,
            apply_migrations_on_startup=apply_migrations,
            seed_demo_data=is_dev and auth_mode.lower() == "localjwt" and seed_demo,
            auth_mode=auth_mode,
            oidc_authority=oidc_authority,
            oidc_audience=oidc_audience,
            oidc_auto_provision_users=oidc_auto_provision,
            jwt_issuer=jwt_issuer,
            jwt_audience=jwt_audience,
            jwt_secret_key=jwt_secret,
            jwt_expiration_minutes=jwt_exp,
            event_bus_channel_capacity=bus_cap,
            event_bus_max_delivery_attempts=bus_attempts,
            event_bus_initial_retry_delay_ms=bus_delay,
            cors_allowed_origins=cors_origins,
            otel_service_name=otel_service,
            otlp_endpoint=raw_otlp_http or raw_otlp,
            otlp_http_endpoint=resolved_http,
            oidc_require_https_metadata=oidc_require_https,
            oidc_metadata_address=oidc_metadata_address,
        )


# Argon2id PHC Password Hasher with legacy PBKDF2-HMAC-SHA512 fallback
class Argon2idPasswordHasher:
    SALT_SIZE = 16
    HASH_SIZE = 32
    MEMORY_KIB = 19_456
    TIME_COST = 2
    PARALLELISM = 1
    LEGACY_PBKDF2_ITERATIONS = 100_000

    def __init__(self) -> None:
        self._argon2 = Argon2LibraryHasher(
            time_cost=self.TIME_COST,
            memory_cost=self.MEMORY_KIB,
            parallelism=self.PARALLELISM,
            hash_len=self.HASH_SIZE,
            salt_len=self.SALT_SIZE,
            type=Argon2Type.ID,
        )

    def hash_password(self, password: str, salt: bytes | None = None) -> str:
        salt_bytes = secrets.token_bytes(self.SALT_SIZE) if salt is None else salt
        encoded = argon2_hash_secret(
            secret=password.encode("utf-8"),
            salt=salt_bytes,
            time_cost=self.TIME_COST,
            memory_cost=self.MEMORY_KIB,
            parallelism=self.PARALLELISM,
            hash_len=self.HASH_SIZE,
            type=Argon2Type.ID,
            version=19,
        )
        return encoded.decode("ascii")

    def verify_password(self, password: str, password_hash: str) -> bool:
        if not password_hash:
            return False
        if password_hash.startswith("$argon2id$"):
            return self._verify_argon2id_phc(password, password_hash)
        return self._verify_legacy_pbkdf2(password, password_hash)

    def _verify_argon2id_phc(self, password: str, phc_hash: str) -> bool:
        parts = phc_hash.split("$")
        if len(parts) != 6 or parts[1] != "argon2id" or parts[2] != "v=19":
            return False
        params: dict[str, int] = {}
        for token in parts[3].split(","):
            if "=" not in token:
                return False
            k, v = token.split("=", 1)
            if not v.isdigit():
                return False
            params[k] = int(v)
        m = params.get("m", 0)
        t = params.get("t", 0)
        p = params.get("p", 0)
        if not (8 <= m <= 524_288 and 1 <= t <= 32 and 1 <= p <= 16):
            return False
        try:
            return bool(self._argon2.verify(phc_hash, password))
        except (VerifyMismatchError, VerificationError, InvalidHashError, ValueError):
            return False

    def _verify_legacy_pbkdf2(self, password: str, password_hash: str) -> bool:
        parts = password_hash.split("-")
        if len(parts) != 2:
            return False
        try:
            expected_hash = bytes.fromhex(parts[0])
            salt_bytes = bytes.fromhex(parts[1])
        except ValueError:
            return False
        if len(expected_hash) != self.HASH_SIZE or not salt_bytes:
            return False
        computed_hash = hashlib.pbkdf2_hmac(
            "sha512",
            password.encode("utf-8"),
            salt_bytes,
            self.LEGACY_PBKDF2_ITERATIONS,
            dklen=self.HASH_SIZE,
        )
        return hmac.compare_digest(expected_hash, computed_hash)


_ALLOWED_OIDC_ALGORITHMS: tuple[str, ...] = (
    "RS256",
    "RS384",
    "RS512",
    "PS256",
    "PS384",
    "PS512",
    "ES256",
    "ES384",
    "ES512",
    "EdDSA",
)


class Hs512JwtProvider:
    def __init__(
        self,
        issuer: str,
        audience: str,
        secret_key: str,
        expiration_minutes: int = 480,
    ) -> None:
        self._issuer = issuer
        self._audience = audience
        self._secret_bytes = secret_key.encode("utf-8")
        self._expiration_minutes = expiration_minutes

    def create_token(
        self,
        user_id: UUID,
        identity_id: str,
        email: str,
        roles: Sequence[str],
    ) -> str:
        now_ts = int(time.time())
        payload: dict[str, Any] = {
            "sub": str(user_id),
            "identity_id": identity_id,
            "email": email,
            "roles": list(roles),
            "jti": str(uuid4()),
            "iss": self._issuer,
            "aud": self._audience,
            "iat": now_ts,
            "nbf": now_ts,
            "exp": now_ts + self._expiration_minutes * 60,
        }
        return jwt.encode(payload, self._secret_bytes, algorithm="HS512")

    def verify_token(self, token: str) -> dict[str, Any] | None:
        try:
            decoded = jwt.decode(
                token,
                self._secret_bytes,
                algorithms=["HS512"],
                issuer=self._issuer or None,
                audience=self._audience or None,
                leeway=30,
                options={
                    "require": ["exp", "iss", "aud", "sub"],
                    "verify_exp": True,
                    "verify_nbf": True,
                    "verify_iss": bool(self._issuer),
                    "verify_aud": bool(self._audience),
                },
            )
            return decoded if isinstance(decoded, dict) else None
        except Exception:
            return None


class OidcJwtVerifier:
    def __init__(
        self,
        authority: str,
        audience: str | None = None,
        require_https_metadata: bool = True,
        metadata_address: str | None = None,
    ) -> None:
        self._authority = authority.strip().rstrip("/")
        self._audience = audience.strip() if audience and audience.strip() else None
        self._metadata_address = metadata_address.strip() if metadata_address and metadata_address.strip() else None
        self._require_https = require_https_metadata
        self._issuer: str | None = None
        self._jwks_client: jwt.PyJWKClient | None = None
        self._discovery_expires_at: float = 0.0

    def verify_token(self, token: str) -> dict[str, Any] | None:
        try:
            header = jwt.get_unverified_header(token)
            alg = header.get("alg")
            if not isinstance(alg, str) or alg not in _ALLOWED_OIDC_ALGORITHMS:
                return None

            issuer, jwks_client = self._ensure_discovery()
            if not self._audience:
                return None
            signing_key = jwks_client.get_signing_key_from_jwt(token)

            decoded = jwt.decode(
                token,
                signing_key.key,
                algorithms=[alg],
                issuer=issuer,
                audience=self._audience,
                leeway=30,
                options={
                    "require": ["exp", "iss", "aud", "sub"],
                    "verify_exp": True,
                    "verify_nbf": True,
                    "verify_iss": True,
                    "verify_aud": True,
                },
            )
            return decoded if isinstance(decoded, dict) else None
        except Exception:
            return None

    def _ensure_discovery(self) -> tuple[str, jwt.PyJWKClient]:
        now = time.monotonic()
        if self._issuer is not None and self._jwks_client is not None and now < self._discovery_expires_at:
            return self._issuer, self._jwks_client

        if not self._authority:
            raise ValueError("OIDC authority is not configured.")
        if self._require_https and not self._authority.lower().startswith("https://"):
            raise ValueError("OIDC authority must use HTTPS when RequireHttpsMetadata is enabled.")

        discovery_url = self._metadata_address or f"{self._authority}/.well-known/openid-configuration"
        if self._require_https and not discovery_url.lower().startswith("https://"):
            raise ValueError("OIDC metadata URL must use HTTPS when RequireHttpsMetadata is enabled.")

        with urllib.request.urlopen(discovery_url, timeout=10.0) as resp:
            doc = json.loads(resp.read().decode("utf-8"))

        issuer = str(doc.get("issuer") or "").strip()
        jwks_uri = str(doc.get("jwks_uri") or "").strip()
        if not issuer or not jwks_uri:
            raise ValueError("OIDC discovery document missing issuer or jwks_uri.")
        if self._require_https and not jwks_uri.lower().startswith("https://"):
            raise ValueError("OIDC jwks_uri must use HTTPS when RequireHttpsMetadata is enabled.")

        self._issuer = issuer
        self._jwks_client = jwt.PyJWKClient(jwks_uri, cache_jwk_set=True, lifespan=300, timeout=10)
        self._discovery_expires_at = now + 300.0
        return self._issuer, self._jwks_client


class InMemoryCacheService:
    def __init__(self) -> None:
        self._entries: dict[str, tuple[float, Any]] = {}

    async def get(self, key: str) -> Any | None:
        entry = self._entries.get(key)
        if entry is None:
            return None
        expires_at, val = entry
        if time.monotonic() >= expires_at:
            self._entries.pop(key, None)
            return None
        return val

    async def set(self, key: str, value: Any, ttl_seconds: int = 300) -> None:
        self._entries[key] = (time.monotonic() + ttl_seconds, value)

    async def remove(self, key: str) -> None:
        self._entries.pop(key, None)


# Asynchronous OTLP HTTP JSON Span Exporter
class OtlpHttpSpanExporter:
    def __init__(self, service_name: str, endpoint: str | None) -> None:
        self._service_name = service_name
        self._traces_url: str | None = None
        if endpoint and endpoint.strip():
            base = endpoint.strip().rstrip("/")
            self._traces_url = base if base.endswith("/v1/traces") else f"{base}/v1/traces"
        self._queue: asyncio.Queue[SpanRecord] = asyncio.Queue(maxsize=2048)
        self._task: asyncio.Task[None] | None = None

    def enqueue(self, span: SpanRecord) -> None:
        if self._traces_url is None:
            return
        with suppress(asyncio.QueueFull):
            self._queue.put_nowait(span)

    async def start(self) -> None:
        if self._traces_url is None or self._task is not None:
            return
        set_span_sink(self.enqueue)
        self._task = asyncio.create_task(self._export_loop(), name="modular-monolith-otlp-exporter")

    async def stop(self) -> None:
        set_span_sink(None)
        if self._task is not None:
            self._task.cancel()
            await asyncio.gather(self._task, return_exceptions=True)
            self._task = None

    async def _export_loop(self) -> None:
        while True:
            first = await self._queue.get()
            batch = [first]
            while len(batch) < 64:
                try:
                    batch.append(self._queue.get_nowait())
                except asyncio.QueueEmpty:
                    break
            await self._flush_batch(batch)

    async def _flush_batch(self, spans: list[SpanRecord]) -> None:
        if not self._traces_url or not spans:
            return
        otlp_spans: list[dict[str, Any]] = []
        for s in spans:
            attrs: list[dict[str, Any]] = []
            for k, v in s.attributes.items():
                if isinstance(v, bool):
                    attrs.append({"key": k, "value": {"boolValue": v}})
                elif isinstance(v, int):
                    attrs.append({"key": k, "value": {"intValue": str(v)}})
                else:
                    attrs.append({"key": k, "value": {"stringValue": str(v)}})
            item: dict[str, Any] = {
                "traceId": s.trace_id,
                "spanId": s.span_id,
                "name": s.name,
                "kind": s.kind,
                "startTimeUnixNano": str(s.start_time_unix_nano),
                "endTimeUnixNano": str(s.end_time_unix_nano),
                "attributes": attrs,
                "status": {"code": 2, "message": s.status_error} if s.status_error else {"code": 1},
            }
            if s.parent_span_id:
                item["parentSpanId"] = s.parent_span_id
            otlp_spans.append(item)

        payload = {
            "resourceSpans": [
                {
                    "resource": {
                        "attributes": [
                            {"key": "service.name", "value": {"stringValue": self._service_name}},
                            {"key": "telemetry.sdk.language", "value": {"stringValue": "python"}},
                        ]
                    },
                    "scopeSpans": [{"scope": {"name": "modular_monolith.python"}, "spans": otlp_spans}],
                }
            ]
        }
        body = json.dumps(payload).encode("utf-8")
        url = self._traces_url

        def _post() -> None:
            req = urllib.request.Request(
                url,
                data=body,
                headers={"Content-Type": "application/json"},
                method="POST",
            )
            with urllib.request.urlopen(req, timeout=2.0):
                pass

        with suppress(Exception):
            await asyncio.to_thread(_post)


def create_async_pool(dsn: str) -> Any:
    from psycopg.rows import dict_row
    from psycopg_pool import AsyncConnectionPool

    return AsyncConnectionPool(
        conninfo=dsn,
        min_size=2,
        max_size=20,
        open=False,
        kwargs={"autocommit": True, "row_factory": dict_row},
    )


class PostgresQueryExecutor:
    def __init__(self, pool: Any) -> None:
        self._pool = pool

    async def fetch_all(self, sql: str, params: Sequence[Any] = ()) -> list[dict[str, Any]]:
        async with self._pool.connection() as conn, conn.cursor() as cur:
            await cur.execute(sql, params)
            rows = await cur.fetchall()
            return list(rows)

    async def fetch_one(self, sql: str, params: Sequence[Any] = ()) -> dict[str, Any] | None:
        async with self._pool.connection() as conn, conn.cursor() as cur:
            await cur.execute(sql, params)
            return await cur.fetchone()

    async def fetch_val(self, sql: str, params: Sequence[Any] = ()) -> Any:
        row = await self.fetch_one(sql, params)
        if row is None:
            return None
        return next(iter(row.values()))


async def verify_zero_public_schema_tables(pool: Any) -> None:
    sql = """
        SELECT table_name
        FROM information_schema.tables
        WHERE table_schema = 'public'
          AND table_type = 'BASE TABLE'
        ORDER BY table_name
    """
    async with pool.connection() as conn, conn.cursor() as cur:
        await cur.execute(sql)
        rows = await cur.fetchall()
    if rows:
        leaked = ", ".join(str(r["table_name"]) for r in rows)
        raise RuntimeError(f"Schema isolation violation: tables found in 'public' schema: {leaked}")


async def check_schemas_readiness(pool: Any, schemas: Sequence[str]) -> tuple[bool, float, list[dict[str, Any]]]:
    overall_start = time.perf_counter()
    checks: list[dict[str, Any]] = []
    all_healthy = True
    sql = "SELECT 1 AS ok FROM information_schema.schemata WHERE schema_name = %s"

    for schema_name in schemas:
        t0 = time.perf_counter()
        err_msg: str | None = None
        healthy = False
        try:
            async with pool.connection() as conn, conn.cursor() as cur:
                await cur.execute(sql, (schema_name,))
                row = await cur.fetchone()
                healthy = row is not None
                if not healthy:
                    err_msg = f"Schema '{schema_name}' does not exist."
        except Exception as exc:
            err_msg = str(exc)
            healthy = False

        if not healthy:
            all_healthy = False
        checks.append(
            {
                "name": f"schema:{schema_name}",
                "status": "Healthy" if healthy else "Unhealthy",
                "durationMs": round((time.perf_counter() - t0) * 1000.0, 2),
                "error": err_msg,
            }
        )

    total_ms = round((time.perf_counter() - overall_start) * 1000.0, 2)
    return all_healthy, total_ms, checks


class OutboxWakeupSignal:
    def __init__(self) -> None:
        self._queue: asyncio.Queue[bool] = asyncio.Queue(maxsize=1)

    def pulse(self) -> None:
        with suppress(asyncio.QueueFull):
            self._queue.put_nowait(True)

    async def wait_or_timeout(self, timeout_seconds: float = 2.0) -> None:
        try:
            await asyncio.wait_for(self._queue.get(), timeout=timeout_seconds)
            self._queue.task_done()
        except TimeoutError:
            pass


@dataclass(frozen=True)
class OutboxSql:
    insert_message: str
    fetch_unprocessed: str
    check_consumer: str
    insert_consumer: str
    mark_processed: str


@dataclass(frozen=True)
class InboxSql:
    check_consumer: str
    insert_message: str
    insert_consumer: str


@dataclass(frozen=True)
class DomainEventCodec:
    type_name: str
    serialize: Callable[[Any], dict[str, Any]]
    deserialize: Callable[[dict[str, Any]], DomainEvent]
    handlers: list[tuple[str, Callable[[Any], Awaitable[None]]]]


@dataclass
class ActiveUnitOfWorkScope:
    conn: Any
    staged_ops: list[Callable[[Any], Awaitable[None]]] = field(default_factory=list)
    tracked_entities: list[Entity] = field(default_factory=list)
    wrote_outbox: bool = False

    def stage(self, op: Callable[[Any], Awaitable[None]]) -> None:
        self.staged_ops.append(op)

    def track(self, entity: Entity) -> None:
        if entity not in self.tracked_entities:
            self.tracked_entities.append(entity)


def _canonical_event_name(type_name: str) -> str:
    name = type_name.removesuffix(".v1").rsplit(".", 1)[-1]
    return name + ".v1" if name.endswith("DomainEvent") else type_name


def _normalize_event_payload(value: Any) -> Any:
    if isinstance(value, list):
        return [_normalize_event_payload(item) for item in value]
    if isinstance(value, dict):
        def normalize_key(key: str) -> str:
            first, *rest = key.split("_")
            return first[:1].lower() + first[1:] + "".join(word.capitalize() for word in rest)
        return {normalize_key(key): _normalize_event_payload(item) for key, item in value.items()}
    return value


class ModuleDatabase:
    BATCH_SIZE = 25
    FALLBACK_POLL_SECONDS = 2.0

    def __init__(
        self,
        pool: Any,
        module_name: str,
        schema_name: str,
        db_context_name: str,
        outbox_sql: OutboxSql,
        inbox_sql: InboxSql,
    ) -> None:
        self.pool = pool
        self.module_name = module_name
        self.schema_name = schema_name
        self.db_context_name = db_context_name
        self.outbox_sql = outbox_sql
        self.inbox_sql = inbox_sql
        self.wakeup = OutboxWakeupSignal()
        self._scope_var: ContextVar[ActiveUnitOfWorkScope | None] = ContextVar(
            f"modular_monolith_uow_{schema_name}", default=None
        )
        self._codecs_by_cls: dict[type[DomainEvent], DomainEventCodec] = {}
        self._codecs_by_name: dict[str, DomainEventCodec] = {}
        self._outbox_task: asyncio.Task[None] | None = None
        self._in_flight_batches = 0

    @property
    def is_outbox_busy(self) -> bool:
        return self._in_flight_batches > 0

    def register_domain_event(
        self,
        event_cls: type[DomainEvent],
        type_name: str,
        serialize: Callable[[Any], dict[str, Any]],
        deserialize: Callable[[dict[str, Any]], DomainEvent],
        handlers: list[tuple[str, Callable[[Any], Awaitable[None]]]],
    ) -> None:
        codec = DomainEventCodec(
            type_name=_canonical_event_name(type_name),
            serialize=serialize,
            deserialize=deserialize,
            handlers=handlers,
        )
        self._codecs_by_cls[event_cls] = codec
        self._codecs_by_name[codec.type_name] = codec

    def require_scope(self) -> ActiveUnitOfWorkScope:
        scope = self._scope_var.get()
        if scope is None:
            raise RuntimeError(f"No active UnitOfWork transaction scope for schema '{self.schema_name}'.")
        return scope

    @asynccontextmanager
    async def transaction_scope(self) -> AsyncIterator[ActiveUnitOfWorkScope]:
        existing = self._scope_var.get()
        if existing is not None:
            yield existing
            return

        async with self.pool.connection() as conn:
            scope = ActiveUnitOfWorkScope(conn=conn)
            token = self._scope_var.set(scope)
            try:
                async with conn.transaction():
                    yield scope
            finally:
                self._scope_var.reset(token)

            if scope.wrote_outbox:
                self.wakeup.pulse()

    async def save_changes(self) -> int:
        scope = self.require_scope()
        ops_count = len(scope.staged_ops)
        for op in list(scope.staged_ops):
            await op(scope.conn)
        scope.staged_ops.clear()

        trace_parent = current_traceparent()
        domain_events: list[DomainEvent] = []
        for entity in scope.tracked_entities:
            if entity.domain_events:
                domain_events.extend(entity.domain_events)
                entity.clear_domain_events()

        if domain_events:
            async with scope.conn.cursor() as cur:
                for ev in domain_events:
                    codec = self._codecs_by_cls.get(type(ev))
                    if codec is None:
                        raise RuntimeError(f"Unregistered domain event '{type(ev).__name__}' in {self.module_name}.")
                    payload_json = json.dumps(codec.serialize(ev))
                    await cur.execute(
                        self.outbox_sql.insert_message,
                        (ev.id, codec.type_name, payload_json, trace_parent, ev.occurred_on_utc),
                    )
            scope.wrote_outbox = True

        return ops_count + len(domain_events)

    def wrap_command(self, fn: Callable[[Any], Awaitable[Any]]) -> Callable[[Any], Awaitable[Any]]:
        async def _wrapped(command: Any) -> Any:
            async with self.transaction_scope():
                return await fn(command)

        return _wrapped

    def wrap_inbox_handler(
        self,
        consumer_name: str,
        serialize_event: Callable[[Any], dict[str, Any]],
        inner_fn: Callable[[Any], Awaitable[None]],
        subscription_name: str | None = None,
    ) -> Callable[[IntegrationEvent], Awaitable[None]]:
        receipt = subscription_name or consumer_name
        legacy_handler = consumer_name.rsplit(".", 1)[-1]

        async def _handle(integration_event: IntegrationEvent) -> None:
            async with self.transaction_scope() as scope:
                async with scope.conn.cursor() as cur:
                    await cur.execute(
                        self.inbox_sql.check_consumer,
                        (integration_event.id, receipt, legacy_handler, "%." + legacy_handler),
                    )
                    if await cur.fetchone() is not None:
                        return

                    content_json = json.dumps(serialize_event(integration_event))
                    await cur.execute(
                        self.inbox_sql.insert_message,
                        (
                            integration_event.id,
                            type(integration_event).__name__,
                            content_json,
                            integration_event.occurred_on_utc,
                            utc_now(),
                        ),
                    )
                    await cur.execute(
                        self.inbox_sql.insert_consumer,
                        (integration_event.id, receipt),
                    )

                    if cur.rowcount == 0:
                        return

                await inner_fn(integration_event)
                await self.save_changes()

        return _handle

    async def start_outbox(self) -> None:
        if self._outbox_task is None:
            self._outbox_task = asyncio.create_task(
                self._outbox_loop(),
                name=f"modular-monolith-outbox-{self.schema_name}",
            )

    async def stop_outbox(self) -> None:
        if self._outbox_task is not None:
            self._outbox_task.cancel()
            await asyncio.gather(self._outbox_task, return_exceptions=True)
            self._outbox_task = None

    async def _outbox_loop(self) -> None:
        while True:
            try:
                await self._process_pending()
            except asyncio.CancelledError:
                raise
            except Exception as exc:
                logger.warning("Outbox cycle for %s encountered an error: %s", self.db_context_name, exc)

            await self.wakeup.wait_or_timeout(self.FALLBACK_POLL_SECONDS)

    async def _process_pending(self) -> None:
        deferred: set[UUID] = set()
        while True:
            previous_failures = len(deferred)
            delivered = await self._process_outbox_batch(deferred)
            if delivered + len(deferred) - previous_failures < self.BATCH_SIZE:
                return

    async def _process_outbox_batch(self, deferred: set[UUID] | None = None) -> int:
        if deferred is None:
            deferred = set()
        self._in_flight_batches += 1
        try:
            async with self.pool.connection() as conn, conn.transaction():
                async with conn.cursor() as cur:
                    await cur.execute(self.outbox_sql.fetch_unprocessed, (list(deferred), self.BATCH_SIZE))
                    messages = await cur.fetchall()

                if not messages:
                    return 0

                delivered = 0
                for msg in messages:
                    msg_id: UUID = msg["id"]
                    msg_type: str = msg["type"]
                    raw_content = msg["content"]
                    trace_parent: str | None = msg["trace_parent"]

                    failure_msg: str | None = None
                    with trace_span(
                        f"outbox.dispatch {self.db_context_name}",
                        kind=4,
                        parent_traceparent=trace_parent,
                        attributes={
                            "messaging.outbox.context": self.db_context_name,
                            "messaging.message.id": str(msg_id),
                            "messaging.domain_event.type": msg_type,
                        },
                    ):
                        try:
                            codec = self._codecs_by_name.get(_canonical_event_name(msg_type))
                            if codec is None:
                                raise RuntimeError(f"Unknown outbox event type '{msg_type}'.")
                            data = json.loads(raw_content) if isinstance(raw_content, str) else raw_content
                            data = _normalize_event_payload(data)
                            data.setdefault("id", str(msg_id))
                            data.setdefault("occurredOnUtc", msg["occurred_on_utc"].isoformat())
                            domain_event = codec.deserialize(data)
                            for handler_name, handler_fn in codec.handlers:
                                async with conn.cursor() as cur:
                                    await cur.execute(self.outbox_sql.check_consumer, (msg_id, handler_name))
                                    if await cur.fetchone() is not None:
                                        continue
                                token = outbox_delivery.set(True)
                                try:
                                    await handler_fn(domain_event)
                                finally:
                                    outbox_delivery.reset(token)
                                async with conn.transaction(), conn.cursor() as cur:
                                    await cur.execute(self.outbox_sql.insert_consumer, (msg_id, handler_name))
                        except asyncio.CancelledError:
                            raise
                        except Exception as exc:
                            failure_msg = str(exc)[:2000]
                            logger.error(
                                "Outbox message %s (%s) failed in %s: %s",
                                msg_id,
                                msg_type,
                                self.db_context_name,
                                exc,
                            )

                    async with conn.transaction(), conn.cursor() as cur:
                        await cur.execute(
                            self.outbox_sql.mark_processed,
                            (utc_now() if failure_msg is None else None, failure_msg, msg_id),
                        )

                    if failure_msg is None:
                        delivered += 1
                    else:
                        deferred.add(msg_id)

                return delivered
        finally:
            self._in_flight_batches -= 1
