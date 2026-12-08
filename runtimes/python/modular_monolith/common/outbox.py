from __future__ import annotations

import asyncio
import json
import logging
from contextlib import suppress
from dataclasses import dataclass
from typing import Any

from modular_monolith.common.database import ModuleDatabase, qualified_table
from modular_monolith.common.metrics import OUTBOX_DISPATCHED, OUTBOX_FAILED, metrics
from modular_monolith.common.serialization import decode
from modular_monolith.common.telemetry import trace_span

logger = logging.getLogger("modular_monolith.outbox")


@dataclass(frozen=True)
class OutboxOptions:
    max_attempts: int = 10
    retry_delay_seconds: int = 30


class OutboxProcessor:
    """Dispatches a module's outbox rows to its domain event handlers. Batches are claimed with
    FOR UPDATE SKIP LOCKED, so several instances can poll together; a failed row is retried with
    a delay until it reaches `max_attempts`, then stays parked with its error."""

    BATCH_SIZE = 25
    FALLBACK_POLL_SECONDS = 2.0

    def __init__(self, db: ModuleDatabase, options: OutboxOptions) -> None:
        self._db = db
        self._options = OutboxOptions(max(1, options.max_attempts), max(0, options.retry_delay_seconds))
        self._messages = qualified_table(db.schema_name, "outbox_messages")
        self._consumers = qualified_table(db.schema_name, "outbox_message_consumers")
        self._task: asyncio.Task[None] | None = None
        self._busy = 0

    @property
    def is_busy(self) -> bool:
        return self._busy > 0

    async def start(self) -> None:
        if self._task is None:
            self._task = asyncio.create_task(self._loop(), name=f"outbox-{self._db.schema_name}")

    async def stop(self) -> None:
        if self._task is not None:
            self._task.cancel()
            await asyncio.gather(self._task, return_exceptions=True)
            self._task = None

    async def process_pending(self) -> None:
        """Dispatches batches until no message is due."""
        while await self.process_batch() > 0:
            pass

    async def process_batch(self) -> int:
        """Claims and dispatches one batch; returns how many messages it claimed."""
        self._busy += 1
        try:
            async with self._db.pool.connection() as conn, conn.transaction():
                async with conn.cursor() as cur:
                    await cur.execute(
                        f"SELECT id, type, content, trace_parent, attempt_count FROM {self._messages} "
                        "WHERE processed_on_utc IS NULL AND attempt_count < %s "
                        "AND (next_attempt_on_utc IS NULL OR next_attempt_on_utc <= now()) "
                        "ORDER BY occurred_on_utc LIMIT %s FOR UPDATE SKIP LOCKED",
                        (self._options.max_attempts, self.BATCH_SIZE),
                    )
                    rows = await cur.fetchall()

                for row in rows:
                    error: str | None = None
                    try:
                        await self._dispatch(conn, row)
                    except asyncio.CancelledError:
                        raise
                    except Exception as exc:
                        error = str(exc)[:1900]
                    async with conn.cursor() as cur:
                        if error is None:
                            metrics.add(OUTBOX_DISPATCHED, 1, {"context": self._db.db_context_name})
                            await cur.execute(
                                f"UPDATE {self._messages} SET processed_on_utc = now(), error = NULL, "
                                "next_attempt_on_utc = NULL WHERE id = %s",
                                (row["id"],),
                            )
                        else:
                            metrics.add(OUTBOX_FAILED, 1, {"context": self._db.db_context_name})
                            self._log_failure(row, error)
                            await cur.execute(
                                f"UPDATE {self._messages} SET attempt_count = attempt_count + 1, error = %s, "
                                "next_attempt_on_utc = now() + make_interval(secs => %s) WHERE id = %s",
                                (error, self._options.retry_delay_seconds, row["id"]),
                            )
                return len(rows)
        finally:
            self._busy -= 1

    async def _dispatch(self, conn: Any, row: dict[str, Any]) -> None:
        with trace_span(
            f"outbox.dispatch {self._db.db_context_name}",
            kind=4,
            parent_traceparent=row["trace_parent"],
            attributes={
                "messaging.outbox.context": self._db.db_context_name,
                "messaging.message.id": str(row["id"]),
                "messaging.domain_event.type": row["type"],
            },
        ):
            route = self._db.route(row["type"])
            if route is None:
                raise RuntimeError(f"Unsupported outbox event type '{row['type']}'.")
            content = row["content"]
            event = decode(route.event_type, json.loads(content) if isinstance(content, str) else content)
            async with conn.cursor() as cur:
                await cur.execute(f"SELECT name FROM {self._consumers} WHERE outbox_message_id = %s", (row["id"],))
                done = {r["name"] for r in await cur.fetchall()}
            for handler_name, handler in route.handlers:
                if handler_name in done:
                    continue
                await handler(event)
                async with conn.cursor() as cur:
                    await cur.execute(
                        f"INSERT INTO {self._consumers} (outbox_message_id, name) VALUES (%s, %s) "
                        "ON CONFLICT (outbox_message_id, name) DO NOTHING",
                        (row["id"], handler_name),
                    )

    def _log_failure(self, row: dict[str, Any], error: str) -> None:
        attempt = int(row["attempt_count"]) + 1
        if attempt >= self._options.max_attempts:
            logger.error(
                "Outbox message %s (%s) in %s exhausted %d attempts and stays parked: %s",
                row["id"],
                row["type"],
                self._db.db_context_name,
                attempt,
                error,
            )
        else:
            logger.warning(
                "Outbox message %s (%s) in %s failed attempt %d; retrying in %ds: %s",
                row["id"],
                row["type"],
                self._db.db_context_name,
                attempt,
                self._options.retry_delay_seconds,
                error,
            )

    async def _loop(self) -> None:
        while True:
            try:
                await self.process_pending()
            except asyncio.CancelledError:
                raise
            except Exception as exc:
                logger.warning("Outbox cycle for %s failed: %s", self._db.db_context_name, exc)
            with suppress(TimeoutError):
                await asyncio.wait_for(self._db.wakeup.wait(), timeout=self.FALLBACK_POLL_SECONDS)
            self._db.wakeup.clear()
