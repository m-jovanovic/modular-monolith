from __future__ import annotations

import asyncio
import logging
import re
import time
from collections import deque
from collections.abc import AsyncIterator, Awaitable, Callable, Sequence
from contextlib import asynccontextmanager
from contextvars import ContextVar
from dataclasses import dataclass, field
from typing import Any, TypeVar

from modular_monolith.common.domain import DomainEvent, Entity
from modular_monolith.common.serialization import encode, from_json, to_json
from modular_monolith.common.telemetry import current_traceparent

T = TypeVar("T")

logger = logging.getLogger("modular_monolith.database")


# A server or network that disappears sends no error, and by default Linux waits 15 minutes for an answer to what was
# sent, or 2 hours when nothing was. The outbox and the event consumers would wait as long. The kernel asks the server
# whether it is still there, so these limits do not end a slow query. Where TCP_USER_TIMEOUT does not exist, libpq
# ignores it.
_CLOSE_SILENT_CONNECTIONS = {
    "keepalives_idle": 15,
    "keepalives_interval": 5,
    "keepalives_count": 3,
    "tcp_user_timeout": 30_000,
}


def create_async_pool(dsn: str, max_size: int = 64) -> Any:
    from psycopg.conninfo import conninfo_to_dict
    from psycopg.rows import dict_row
    from psycopg.types.json import set_json_loads
    from psycopg_pool import AsyncConnectionPool

    async def configure(conn: Any) -> None:
        # psycopg keeps at most `prepared_max` statements (100 by default) per connection and drops the
        # least recently used one beyond that. The modules issue more distinct statements than that, and a
        # dropped statement has to run five more times before it is prepared again.
        conn.prepared_max = 256
        # Money in an outbox payload is a JSON number and must not pass through a binary float.
        set_json_loads(from_json, conn)

    return AsyncConnectionPool(
        conninfo=dsn,
        min_size=min(2, max_size),
        max_size=max_size,
        # A slot that cannot reconnect waits 1, 2, 4, ... seconds between attempts, for up to 5 minutes by default,
        # and a request does not start an earlier attempt: 45 s after a 70 s outage of PostgreSQL most requests
        # still waited. Giving up after 5 s and starting over (`check` refills the pool) keeps the waits short.
        reconnect_timeout=5,
        reconnect_failed=AsyncConnectionPool.check,
        open=False,
        # psycopg prepares a statement after five runs on a connection, and PostgreSQL's default
        # `plan_cache_mode` then keeps one cached plan for it instead of planning every call. The list
        # queries hold only the filters the caller set (see `where_clause`), so that plan fits every call.
        # Values in the connection string win.
        kwargs={**_CLOSE_SILENT_CONNECTIONS, **conninfo_to_dict(dsn), "autocommit": True, "row_factory": dict_row},
        configure=configure,
    )


# The connection of the transaction scope this task is in, whichever module opened it. A read issued inside
# a command (a module's public API during order placement) runs on it instead of taking a second pooled
# connection: requests that each hold one connection and wait for another can drain a small pool and stall.
_ambient_connection: ContextVar[Any | None] = ContextVar("modular_monolith_ambient_connection", default=None)


UNIQUE_VIOLATION = "23505"


def is_unique_violation(error: BaseException, index_name: str) -> bool:
    """True when `error` is PostgreSQL's unique violation (SQLSTATE 23505) of the index `index_name`: a
    concurrent write took the value between a command's existence check and its insert."""
    diag = getattr(error, "diag", None)
    return getattr(error, "sqlstate", None) == UNIQUE_VIOLATION and getattr(diag, "constraint_name", None) == index_name


Query = tuple[str, Sequence[Any]]
"""A statement and its parameters."""


def where_clause(filters: Sequence[Query]) -> Query:
    """`WHERE a AND b` and the parameters of `a` and `b` in that order, for the filters a query applies;
    empty when it applies none.

    A filter the caller did not set stays out of the statement. Written as `%s IS NULL OR column = %s` it
    would need a plan made for each call's values to use an index; a statement that holds only its real
    filters gets a plan PostgreSQL can cache. `%s` placeholders bind by position, so each filter carries
    the parameters its text mentions."""
    if not filters:
        return "", ()
    return "WHERE " + " AND ".join(text for text, _ in filters), tuple(p for _, params in filters for p in params)


class PostgresQueryExecutor:
    """The read side. Connections are in autocommit, so a read sends no BEGIN or COMMIT."""

    def __init__(self, pool: Any) -> None:
        self._pool = pool
        self._table_scan = asyncio.Lock()

    @asynccontextmanager
    async def table_scan(self, whole_table: bool) -> AsyncIterator[None]:
        """Runs one search that reads a whole table at a time in this process. The scan is parallel, so a few of
        them would use every processor of the database server and slow down everything else. Open the session
        inside it, or waiting searches would empty the pool."""
        if not whole_table:
            yield
            return
        async with self._table_scan:
            yield

    @asynccontextmanager
    async def _connection(self) -> AsyncIterator[Any]:
        ambient = _ambient_connection.get()
        if ambient is not None:
            yield ambient
            return
        async with self._pool.connection() as conn:
            yield conn

    @asynccontextmanager
    async def session(self) -> AsyncIterator[None]:
        """Runs every read inside the block on one pooled connection. A query that needs a second round
        trip (the lines of the page it just read) would otherwise check a connection out again for it."""
        async with self._connection() as conn:
            token = _ambient_connection.set(conn)
            try:
                yield
            finally:
                _ambient_connection.reset(token)

    async def fetch_batch(self, *queries: Query, plan_per_call: bool = False) -> list[list[dict[str, Any]]]:
        """Sends the statements together in one round trip (libpq pipeline mode) and returns each one's
        rows. For reads that do not depend on each other: a head and its lines.

        `plan_per_call` keeps the statements unprepared, so PostgreSQL plans them for this call's values
        instead of reusing a cached plan: for a text search, whose best plan depends on the term."""
        prepare = False if plan_per_call else None
        async with self._connection() as conn, conn.pipeline():
            cursors = [await conn.execute(sql, params, prepare=prepare) for sql, params in queries]
            return [await cur.fetchall() for cur in cursors]

    async def fetch_page(
        self, count: Query, page: Query, *, plan_per_call: bool = False
    ) -> tuple[int, list[dict[str, Any]]]:
        """One statement gives both reads the same snapshot. The left join keeps the count on an empty page,
        and the ordinal preserves the order chosen by the inner page query across the join."""
        sql = f"""
            SELECT t.page_total, p.*
            FROM ({count[0]}) t(page_total)
            LEFT JOIN (
                SELECT row_number() OVER () AS page_row, items.*
                FROM ({page[0]}) items
            ) p ON true
            ORDER BY p.page_row
        """
        async with self._connection() as conn:
            cur = await conn.execute(sql, (*count[1], *page[1]), prepare=False if plan_per_call else None)
            rows = await cur.fetchall()
        total = rows[0]["page_total"]
        if rows[0]["page_row"] is None:
            return total, []
        for row in rows:
            del row["page_total"], row["page_row"]
        return total, rows

    async def fetch_all(self, sql: str, params: Sequence[Any] = ()) -> list[dict[str, Any]]:
        async with self._connection() as conn, conn.cursor() as cur:
            await cur.execute(sql, params)
            return await cur.fetchall()

    async def fetch_one(self, sql: str, params: Sequence[Any] = ()) -> dict[str, Any] | None:
        async with self._connection() as conn, conn.cursor() as cur:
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
            logger.warning("Readiness check of schema '%s' failed: %r", schema_name, exc)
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


class WakeupSignal:
    """Tells a module's outbox workers that there are rows to claim, one worker at a time."""

    def __init__(self) -> None:
        self._idle: deque[asyncio.Future[None]] = deque()
        self._pending = False

    def pulse(self) -> None:
        """Rows were committed: wakes one idle worker, not all of them. With no idle worker the pulse is
        kept (one, not a count), so the next worker to wait returns at once instead of waiting for the
        fallback poll."""
        if not self.wake_idle():
            self._pending = True

    def wake_idle(self) -> bool:
        """Wakes one idle worker when there is one; nothing is kept otherwise."""
        if not self._idle:
            return False
        self._idle.popleft().set_result(None)
        return True

    async def wait(self, timeout: float | None = None) -> bool:
        """Returns True on a pulse and False when `timeout` seconds passed without one."""
        if self._pending:
            self._pending = False
            return True
        waiter: asyncio.Future[None] = asyncio.get_running_loop().create_future()
        self._idle.append(waiter)
        try:
            await asyncio.wait([waiter], timeout=timeout)
        finally:
            # Timed out or cancelled: this worker is no longer idle. A pulsed waiter was already removed.
            if not waiter.done():
                self._idle.remove(waiter)
        return waiter.done()


class ModuleDatabase:
    """A module's unit of work over its own schema, like an EF Core DbContext: one transaction per scope,
    staged writes, tracked aggregates, and their domain events written to `<schema>.outbox_messages`
    in the same transaction. Each module subclasses it with its own queries and writes."""

    def __init__(self, pool: Any, module_name: str, schema_name: str, db_context_name: str) -> None:
        self.pool = pool
        self.module_name = module_name
        self.schema_name = schema_name
        self.db_context_name = db_context_name
        self.wakeup = WakeupSignal()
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

    def current_scope(self) -> ActiveUnitOfWorkScope | None:
        """The transaction scope this task is in, if any."""
        return self._scope_var.get()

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
            ambient_token = _ambient_connection.set(conn)
            try:
                async with conn.transaction():
                    yield scope
            finally:
                _ambient_connection.reset(ambient_token)
                self._scope_var.reset(token)

            if scope.wrote_outbox:
                self.wakeup.pulse()

    @asynccontextmanager
    async def read_connection(self) -> AsyncIterator[Any]:
        """The open scope's connection, or a pooled autocommit one when no transaction is open: a read on
        its own (an idempotency lookup, the unlocked read before a compare-and-set) needs no BEGIN/COMMIT."""
        scope = self._scope_var.get()
        if scope is not None:
            yield scope.conn
            return
        async with self.pool.connection() as conn:
            yield conn

    def transactional(self, fn: Callable[[Any], Awaitable[T]]) -> Callable[[Any], Awaitable[T]]:
        """Wraps a command handler so it runs inside one transaction scope."""

        async def _wrapped(command: Any) -> T:
            async with self.transaction_scope():
                return await fn(command)

        return _wrapped

    def write(self, sql: str, params: Sequence[Any], entity: Entity | None = None) -> None:
        """Stages one statement for `save_changes` and tracks `entity`, whose domain events are saved with it.
        The parameters are read now, not at `save_changes`: change the aggregate before staging it."""
        scope = self.require_scope()
        if entity is not None:
            scope.track(entity)

        async def _op(conn: Any) -> None:
            await conn.execute(sql, params)

        scope.stage(_op)

    async def save_changes(self) -> None:
        scope = self.require_scope()
        # The staged writes and the outbox rows travel in one round trip (libpq pipeline mode) instead of
        # one per statement. A staged write that reads its result back (`fetchone`) still gets it at once.
        async with scope.conn.pipeline():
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
                            raise RuntimeError(
                                f"Unregistered domain event '{type(ev).__name__}' in {self.module_name}."
                            )
                        await cur.execute(
                            f"INSERT INTO {self._outbox_table} (id, type, content, trace_parent, occurred_on_utc) "
                            "VALUES (%s, %s, %s::jsonb, %s, %s)",
                            (ev.id, wire, to_json(encode(ev)), trace_parent, ev.occurred_on_utc),
                        )
                scope.wrote_outbox = True
