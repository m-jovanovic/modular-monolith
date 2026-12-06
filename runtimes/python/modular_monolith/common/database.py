from __future__ import annotations

import asyncio
import json
import re
import time
from collections.abc import AsyncIterator, Awaitable, Callable, Sequence
from contextlib import asynccontextmanager
from contextvars import ContextVar
from dataclasses import dataclass, field
from typing import Any, TypeVar

from modular_monolith.common.domain import DomainEvent, Entity
from modular_monolith.common.serialization import encode
from modular_monolith.common.telemetry import current_traceparent

T = TypeVar("T")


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


_IDENTIFIER = re.compile(r"^[a-z][a-z0-9_]*$")


def qualified_table(schema: str, table: str) -> str:
    """Builds `schema.table` after checking both are plain lowercase identifiers (they end up in SQL text)."""
    if not _IDENTIFIER.match(schema) or not _IDENTIFIER.match(table):
        raise ValueError(f"Invalid schema or table name '{schema}.{table}'.")
    return f"{schema}.{table}"


def outbox_wire_name(event_type: type[DomainEvent]) -> str:
    """The outbox `type` column: the event class name plus a version, identical in every runtime."""
    return f"{event_type.__name__}.v1"


DomainEventHandler = Callable[[Any], Awaitable[None]]


@dataclass(frozen=True)
class DomainEventRoute:
    event_type: type[DomainEvent]
    handlers: tuple[tuple[str, DomainEventHandler], ...]


class ModuleDatabase:
    """A module's unit of work over its own schema, like an EF Core DbContext: one transaction per scope,
    staged writes, tracked aggregates, and their domain events written to `<schema>.outbox_messages`
    in the same transaction. Each module subclasses it with its own queries and writes."""

    def __init__(self, pool: Any, module_name: str, schema_name: str, db_context_name: str) -> None:
        self.pool = pool
        self.module_name = module_name
        self.schema_name = schema_name
        self.db_context_name = db_context_name
        self.wakeup = asyncio.Event()
        self._outbox_table = qualified_table(schema_name, "outbox_messages")
        self._scope_var: ContextVar[ActiveUnitOfWorkScope | None] = ContextVar(
            f"modular_monolith_uow_{schema_name}", default=None
        )
        self._routes: dict[str, DomainEventRoute] = {}

    def on(self, event_type: type[DomainEvent], handler_name: str, handler: DomainEventHandler) -> None:
        """Runs `handler` for every `event_type` the outbox dispatches from this schema."""
        wire = outbox_wire_name(event_type)
        existing = self._routes.get(wire)
        handlers = (existing.handlers if existing else ()) + ((handler_name, handler),)
        self._routes[wire] = DomainEventRoute(event_type, handlers)

    def route(self, wire_name: str) -> DomainEventRoute | None:
        return self._routes.get(wire_name)

    def require_scope(self) -> ActiveUnitOfWorkScope:
        scope = self._scope_var.get()
        if scope is None:
            raise RuntimeError(f"No active transaction scope for schema '{self.schema_name}'.")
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
                self.wakeup.set()

    def transactional(self, fn: Callable[[Any], Awaitable[T]]) -> Callable[[Any], Awaitable[T]]:
        """Wraps a command handler so it runs inside one transaction scope."""

        async def _wrapped(command: Any) -> T:
            async with self.transaction_scope():
                return await fn(command)

        return _wrapped

    async def save_changes(self) -> int:
        scope = self.require_scope()
        ops_count = len(scope.staged_ops)
        for op in list(scope.staged_ops):
            await op(scope.conn)
        scope.staged_ops.clear()

        domain_events: list[DomainEvent] = []
        for entity in scope.tracked_entities:
            if entity.domain_events:
                domain_events.extend(entity.domain_events)
                entity.clear_domain_events()

        if domain_events:
            trace_parent = current_traceparent()
            async with scope.conn.cursor() as cur:
                for ev in domain_events:
                    wire = outbox_wire_name(type(ev))
                    if wire not in self._routes:
                        raise RuntimeError(f"Unregistered domain event '{type(ev).__name__}' in {self.module_name}.")
                    await cur.execute(
                        f"INSERT INTO {self._outbox_table} (id, type, content, trace_parent, occurred_on_utc) "
                        "VALUES (%s, %s, %s::jsonb, %s, %s)",
                        (ev.id, wire, json.dumps(encode(ev)), trace_parent, ev.occurred_on_utc),
                    )
            scope.wrote_outbox = True

        return ops_count + len(domain_events)
