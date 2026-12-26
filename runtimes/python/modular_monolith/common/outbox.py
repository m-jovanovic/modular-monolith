from __future__ import annotations

import asyncio
import json
import logging
import time
from collections.abc import Sequence
from dataclasses import dataclass
from datetime import UTC, datetime
from typing import Any
from uuid import UUID

from modular_monolith.common.database import ModuleDatabase, qualified_table
from modular_monolith.common.metrics import OUTBOX_DISPATCHED, OUTBOX_FAILED, OUTBOX_PARKED, metrics
from modular_monolith.common.serialization import decode
from modular_monolith.common.telemetry import trace_span

logger = logging.getLogger("modular_monolith.outbox")


@dataclass(frozen=True)
class OutboxOptions:
    max_attempts: int = 10
    retry_delay_seconds: int = 30
    retention_days: int = 7
    # Workers per module in this process, after the pool guard (`AppSettings.outbox_workers_per_module`).
    workers: int = 4
    # Messages of its batch one worker has in flight. It follows `EventBus__ConsumerConcurrency`, the number
    # of them one subscription handles at the same time.
    dispatch_concurrency: int = 1


@dataclass(frozen=True)
class _DispatchOutcome:
    """What one dispatched message writes back: the handlers that ran, and the error when one failed."""

    row: dict[str, Any]
    handlers_that_ran: tuple[str, ...]
    error: str | None


@dataclass(frozen=True)
class FailedOutboxMessage:
    """An unprocessed outbox message whose last dispatch failed."""

    id: UUID
    module: str
    type: str
    occurred_on_utc: datetime
    attempts: int
    # Every attempt is used up: the message stays until someone retries it.
    is_parked: bool
    next_attempt_on_utc: datetime | None
    error: str


MAX_FAILED_LISTED = 100
RETENTION_BATCH_SIZE = 1000
RETENTION_INTERVAL_SECONDS = 3600.0
MIN_RETRY_DELAY_SECONDS = 1.0
# A worker waits this long for a message, and then leaves it to finish on its own, so one slow subscriber does not
# hold up the module's other events. While any message is left, something is slow and the wait is short.
PATIENCE_SECONDS = 1.0
SHORT_PATIENCE_SECONDS = 0.025
# Bounds the messages that finish on their own, per module. At the limit the workers wait again.
MAX_LEFT = 1000
# No other process claims a left message during its lease, which is renewed until the message is finished. If the
# process dies, the message is dispatched again when the lease ends. A normal stop gives the leases back.
LEASE_SECONDS = 5.0
LEASE_INTERVAL_SECONDS = 1.0
RELEASE_TIMEOUT_SECONDS = 2.0


def next_outbox_attempt(attempts: int, age_seconds: float, retry_delay_seconds: float) -> tuple[int, float]:
    """The attempt count of a message that failed again, and how long it waits for the next attempt. A young
    message waits a quarter of its age, so it is handled soon after a short outage. The quick retries count only
    once per `retry_delay_seconds` of its age, so it is parked as late as if every wait were a full delay."""
    delay = max(MIN_RETRY_DELAY_SECONDS, age_seconds / 4)
    if delay < retry_delay_seconds:
        return max(1, attempts, 1 + int(age_seconds // retry_delay_seconds)), delay
    return attempts + 1, retry_delay_seconds


def _purge_sql(messages: str, consumers: str, foreign_key: str) -> str:
    """Deletes one batch of expired processed messages and their consumer rows, returning the count."""
    return (
        f"WITH expired AS (DELETE FROM {messages} WHERE id IN ("
        f"SELECT id FROM {messages} WHERE processed_on_utc < now() - make_interval(days => %s) "
        f"ORDER BY processed_on_utc LIMIT {RETENTION_BATCH_SIZE}) RETURNING id), "
        f"consumers AS (DELETE FROM {consumers} WHERE {foreign_key} IN (SELECT id FROM expired)) "
        "SELECT COUNT(*)::int AS deleted FROM expired"
    )


class OutboxProcessor:
    """Dispatches a module's outbox rows to its domain event handlers with `workers` competing workers.
    Batches are claimed with FOR UPDATE SKIP LOCKED, so workers and instances can poll together; a failed
    row is retried with a delay until it reaches `max_attempts`, then stays parked with its error."""

    BATCH_SIZE = 25
    FALLBACK_POLL_SECONDS = 2.0

    def __init__(self, db: ModuleDatabase, options: OutboxOptions) -> None:
        self._db = db
        self._options = OutboxOptions(
            max(1, options.max_attempts),
            max(0, options.retry_delay_seconds),
            options.retention_days,
            max(1, options.workers),
            max(1, options.dispatch_concurrency),
        )
        self._messages = qualified_table(db.schema_name, "outbox_messages")
        self._consumers = qualified_table(db.schema_name, "outbox_message_consumers")
        self._purge_statements = (
            _purge_sql(self._messages, self._consumers, "outbox_message_id"),
            _purge_sql(
                qualified_table(db.schema_name, "inbox_messages"),
                qualified_table(db.schema_name, "inbox_message_consumers"),
                "inbox_message_id",
            ),
        )
        self._tasks: list[asyncio.Task[None]] = []
        self._busy = 0
        # The messages that finish on their own.
        self._left: dict[UUID, asyncio.Task[None]] = {}

    @property
    def module_name(self) -> str:
        return self._db.module_name

    @property
    def is_busy(self) -> bool:
        return self._busy > 0 or bool(self._left)

    async def start(self) -> None:
        if not self._tasks:
            self._tasks = [
                asyncio.create_task(self._loop(index), name=f"outbox-{self._db.schema_name}-{index}")
                for index in range(self._options.workers)
            ]
            self._tasks.append(asyncio.create_task(self._renew_leases(), name=f"leases-{self._db.schema_name}"))

    async def stop(self) -> None:
        """Stops the workers and gives back the leases, so another process can dispatch the messages that were still
        being handled at once."""
        tasks, self._tasks = self._tasks, []
        for task in tasks:
            task.cancel()
        await asyncio.gather(*tasks, return_exceptions=True)
        if self._left:
            try:
                async with asyncio.timeout(RELEASE_TIMEOUT_SECONDS), self._db.pool.connection() as conn:
                    await self._lease(conn, list(self._left), 0)
            except Exception as exc:
                logger.warning(
                    "Giving back the leases of slow outbox messages in %s failed: %s", self._db.db_context_name, exc
                )
        left = list(self._left.values())
        for task in left:
            task.cancel()
        await asyncio.gather(*left, return_exceptions=True)

    async def process_pending(self) -> None:
        """Dispatches batches until one comes back short: a batch that was not full left nothing due, so
        claiming again would only cost an empty transaction on every wakeup."""
        while await self.process_batch() == self.BATCH_SIZE:
            pass

    async def process_batch(self) -> int:
        """Claims and dispatches one batch; returns how many messages it claimed."""
        self._busy += 1
        try:
            async with self._db.pool.connection() as conn, conn.transaction():
                async with conn.cursor() as cur:
                    await cur.execute(
                        f"SELECT id, type, content, occurred_on_utc, trace_parent, attempt_count FROM {self._messages} "
                        "WHERE processed_on_utc IS NULL AND attempt_count < %s "
                        "AND (next_attempt_on_utc IS NULL OR next_attempt_on_utc <= now()) "
                        "ORDER BY occurred_on_utc LIMIT %s FOR UPDATE SKIP LOCKED",
                        (self._options.max_attempts, self.BATCH_SIZE),
                    )
                    rows = await cur.fetchall()

                # A full batch means there is probably more: one more idle worker starts claiming while
                # this one dispatches, so the number of busy workers grows with the backlog.
                if len(rows) == self.BATCH_SIZE:
                    self._db.wakeup.wake_idle()

                handled_before = await self._handled_before(conn, rows)
                outcomes, left = await self._dispatch_all(rows, handled_before)
                await self._complete_batch(conn, outcomes)
                if left:
                    await self._lease(conn, left, LEASE_SECONDS)
                return len(rows)
        finally:
            self._busy -= 1

    async def list_failed(self) -> list[FailedOutboxMessage]:
        """This module's failed messages, parked ones first, then newest first."""
        async with self._db.pool.connection() as conn, conn.cursor() as cur:
            await cur.execute(
                "SELECT id, type, occurred_on_utc, attempt_count, next_attempt_on_utc, "
                f"COALESCE(error, '') AS error FROM {self._messages} "
                "WHERE processed_on_utc IS NULL AND attempt_count > 0 "
                "ORDER BY (attempt_count >= %s) DESC, occurred_on_utc DESC, id DESC LIMIT %s",
                (self._options.max_attempts, MAX_FAILED_LISTED),
            )
            rows = await cur.fetchall()
        messages: list[FailedOutboxMessage] = []
        for row in rows:
            is_parked = row["attempt_count"] >= self._options.max_attempts
            messages.append(
                FailedOutboxMessage(
                    id=row["id"],
                    module=self.module_name,
                    type=row["type"],
                    occurred_on_utc=row["occurred_on_utc"],
                    attempts=row["attempt_count"],
                    is_parked=is_parked,
                    next_attempt_on_utc=None if is_parked else row["next_attempt_on_utc"],
                    error=row["error"],
                )
            )
        return messages

    async def retry_failed(self, message_id: UUID) -> bool:
        """Makes a failed message due now and wakes a worker; False when it is not a failed, unprocessed one."""
        async with self._db.pool.connection() as conn, conn.cursor() as cur:
            # The attempt count stays above zero, so the handlers that already ran are still skipped.
            await cur.execute(
                f"UPDATE {self._messages} SET attempt_count = LEAST(1, %s - 1), next_attempt_on_utc = NULL "
                "WHERE id = %s AND processed_on_utc IS NULL AND attempt_count > 0",
                (self._options.max_attempts, message_id),
            )
            retried = cur.rowcount > 0
        if retried:
            self._db.wakeup.pulse()
        return retried

    async def purge_expired(self) -> int:
        """Deletes processed outbox messages and inbox records older than `retention_days`, in batches."""
        if self._options.retention_days <= 0:
            return 0
        purged = 0
        for sql in self._purge_statements:
            while True:
                async with self._db.pool.connection() as conn, conn.cursor() as cur:
                    await cur.execute(sql, (self._options.retention_days,))
                    row = await cur.fetchone()
                deleted = int(row["deleted"]) if row else 0
                purged += deleted
                if deleted < RETENTION_BATCH_SIZE:
                    break
        return purged

    async def _purge_if_due(self, next_purge: float) -> float:
        if time.monotonic() < next_purge:
            return next_purge
        try:
            purged = await self.purge_expired()
            if purged > 0:
                logger.info("Purged %d expired outbox and inbox messages for %s", purged, self._db.db_context_name)
        except asyncio.CancelledError:
            raise
        except Exception as exc:
            logger.warning("Purging expired messages failed for %s: %s", self._db.db_context_name, exc)
        return time.monotonic() + RETENTION_INTERVAL_SECONDS

    async def _handled_before(self, conn: Any, rows: list[dict[str, Any]]) -> dict[Any, set[str]]:
        """The handlers an earlier attempt already ran, per message. Only a retried message can have any:
        each handler is recorded once it succeeds."""
        handled: dict[Any, set[str]] = {}
        retried = [row["id"] for row in rows if row["attempt_count"] > 0]
        if retried:
            cur = await conn.execute(
                f"SELECT outbox_message_id, name FROM {self._consumers} WHERE outbox_message_id = ANY(%s)", (retried,)
            )
            for consumer in await cur.fetchall():
                handled.setdefault(consumer["outbox_message_id"], set()).add(consumer["name"])
        return handled

    async def _dispatch_all(
        self, rows: list[dict[str, Any]], handled_before: dict[Any, set[str]]
    ) -> tuple[list[_DispatchOutcome], list[UUID]]:
        """Starts the messages in claim order with at most `dispatch_concurrency` of them in flight, so 1
        finishes each message before it starts the next. Returns the outcomes and the ids of the messages it
        left."""
        outcomes: list[_DispatchOutcome] = []
        left: list[UUID] = []
        pending = iter(rows)

        async def lane() -> None:
            for row in pending:
                outcome = await self._dispatch_or_leave(row, handled_before.get(row["id"], set()))
                if outcome is None:
                    left.append(row["id"])
                else:
                    outcomes.append(outcome)

        async with asyncio.TaskGroup() as lanes:
            for _ in range(min(len(rows), self._options.dispatch_concurrency)):
                lanes.create_task(lane())
        return outcomes, left

    async def _dispatch_or_leave(self, row: dict[str, Any], handled_before: set[str]) -> _DispatchOutcome | None:
        """Dispatches one message and waits for it, but not longer than its patience. A message that takes longer
        keeps running and writes its own outcome; this returns None. With a `dispatch_concurrency` of 1 the
        messages are handled in order, so the next one always waits."""
        if row["id"] in self._left:
            # Its lease ended because it could not be renewed, but this process still handles it.
            return None
        if self._options.dispatch_concurrency == 1:
            return await self._dispatch(row, handled_before)
        dispatch = asyncio.create_task(self._dispatch(row, handled_before))
        try:
            await asyncio.wait({dispatch}, timeout=SHORT_PATIENCE_SECONDS if self._left else PATIENCE_SECONDS)
            if dispatch.done() or len(self._left) >= MAX_LEFT:
                return await dispatch
        except asyncio.CancelledError:
            dispatch.cancel()
            await asyncio.gather(dispatch, return_exceptions=True)
            raise
        if not self._left:
            logger.warning(
                "Outbox message %s (%s) in %s is slow; the outbox continues without waiting for it",
                row["id"],
                row["type"],
                self._db.db_context_name,
            )
        message_id = row["id"]
        finish = asyncio.create_task(self._finish_left(message_id, dispatch))
        self._left[message_id] = finish
        finish.add_done_callback(lambda _: self._left.pop(message_id, None))
        return None

    async def _finish_left(self, message_id: UUID, dispatch: asyncio.Task[_DispatchOutcome]) -> None:
        """Waits for a message that no batch waits for and writes its outcome. If the write fails, the message is
        dispatched again when its lease ends."""
        try:
            outcome = await dispatch
            async with self._db.pool.connection() as conn, conn.transaction():
                # The batch that claimed the message may still hold its row. The update waits for that commit.
                await self._complete_batch(conn, [outcome])
        except asyncio.CancelledError:
            dispatch.cancel()
            await asyncio.gather(dispatch, return_exceptions=True)
            raise
        except Exception as exc:
            logger.error(
                "Writing the outcome of slow outbox message %s in %s failed: %s",
                message_id,
                self._db.db_context_name,
                exc,
            )

    async def _renew_leases(self) -> None:
        """Keeps other processes from claiming the messages that finish on their own, with one statement for all of
        them."""
        while True:
            await asyncio.sleep(LEASE_INTERVAL_SECONDS)
            if not self._left:
                continue
            try:
                async with self._db.pool.connection() as conn:
                    await self._lease(conn, list(self._left), LEASE_SECONDS)
            except Exception as exc:
                logger.warning(
                    "Renewing the leases of slow outbox messages in %s failed: %s", self._db.db_context_name, exc
                )

    async def _lease(self, conn: Any, message_ids: list[UUID], seconds: float) -> None:
        # Skips a message that a batch or its own outcome is writing at this moment: both set what comes next.
        await conn.execute(
            f"UPDATE {self._messages} SET next_attempt_on_utc = clock_timestamp() + make_interval(secs => %s) "
            f"WHERE id IN (SELECT id FROM {self._messages} WHERE id = ANY(%s::uuid[]) AND processed_on_utc IS NULL "
            "FOR UPDATE SKIP LOCKED)",
            (seconds, message_ids),
        )

    async def _complete_batch(self, conn: Any, outcomes: list[_DispatchOutcome]) -> None:
        """The batch commits or rolls back as one transaction, so what its messages have to write back (the
        handlers that ran, the messages that are done) is written once at the end, not after every message."""
        context = {"context": self._db.db_context_name}
        processed = [outcome.row["id"] for outcome in outcomes if outcome.error is None]
        handled = [(outcome.row["id"], name) for outcome in outcomes for name in outcome.handlers_that_ran]
        if processed:
            metrics.add(OUTBOX_DISPATCHED, len(processed), context)
        for outcome in outcomes:
            if outcome.error is None:
                continue
            metrics.add(OUTBOX_FAILED, 1, context)
            attempts, delay = next_outbox_attempt(
                outcome.row["attempt_count"],
                (datetime.now(UTC) - outcome.row["occurred_on_utc"]).total_seconds(),
                self._options.retry_delay_seconds,
            )
            if attempts >= self._options.max_attempts:
                metrics.add(OUTBOX_PARKED, 1, context)
            self._log_failure(outcome.row, attempts, delay, outcome.error)
            await conn.execute(
                f"UPDATE {self._messages} SET attempt_count = %s, error = %s, "
                "next_attempt_on_utc = clock_timestamp() + make_interval(secs => %s) WHERE id = %s",
                (attempts, outcome.error, delay, outcome.row["id"]),
            )
        if processed or handled:
            await conn.execute(
                f"WITH handled AS (INSERT INTO {self._consumers} (outbox_message_id, name) "
                "SELECT * FROM unnest(%s::uuid[], %s::text[]) ON CONFLICT (outbox_message_id, name) DO NOTHING) "
                f"UPDATE {self._messages} SET processed_on_utc = now(), error = NULL, next_attempt_on_utc = NULL "
                "WHERE id = ANY(%s::uuid[])",
                ([message_id for message_id, _ in handled], [name for _, name in handled], processed),
            )

    async def _dispatch(self, row: dict[str, Any], handled_before: set[str]) -> _DispatchOutcome:
        handlers_that_ran: list[str] = []
        try:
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
                payload = json.loads(content) if isinstance(content, str) else content
                # A retry must keep the original inbox key and timestamp even if the payload omits them.
                event = decode(
                    route.event_type,
                    {**payload, "id": str(row["id"]), "occurredOnUtc": row["occurred_on_utc"].isoformat()},
                )
                for handler_name, handler in route.handlers:
                    if handler_name in handled_before:
                        continue
                    await handler(event)
                    handlers_that_ran.append(handler_name)
        except Exception as exc:
            return _DispatchOutcome(row, tuple(handlers_that_ran), str(exc)[:1900])
        return _DispatchOutcome(row, tuple(handlers_that_ran), None)

    def _log_failure(self, row: dict[str, Any], attempts: int, delay: float, error: str) -> None:
        if attempts >= self._options.max_attempts:
            logger.error(
                "Outbox message %s (%s) in %s exhausted %d attempts and stays parked: %s",
                row["id"],
                row["type"],
                self._db.db_context_name,
                attempts,
                error,
            )
        else:
            logger.warning(
                "Outbox message %s (%s) in %s failed attempt %d; retrying in %.1fs: %s",
                row["id"],
                row["type"],
                self._db.db_context_name,
                attempts,
                delay,
                error,
            )

    async def _loop(self, index: int) -> None:
        # The first worker also claims at startup, purges, and polls on a timer for rows no pulse announces
        # (a retry that became due, rows a stopped instance left). The others run only when pulsed, so idle
        # workers add no database load.
        polls = index == 0
        next_purge = time.monotonic()
        while True:
            if not polls:
                await self._db.wakeup.wait()
            try:
                await self.process_pending()
            except asyncio.CancelledError:
                raise
            except Exception as exc:
                logger.warning("Outbox cycle for %s failed: %s", self._db.db_context_name, exc)
            if polls:
                next_purge = await self._purge_if_due(next_purge)
                await self._db.wakeup.wait(self.FALLBACK_POLL_SECONDS)


async def list_failed_messages(outboxes: Sequence[OutboxProcessor]) -> list[FailedOutboxMessage]:
    """The failed messages of every module, parked ones first, then newest first."""
    messages = [message for outbox in outboxes for message in await outbox.list_failed()]
    messages.sort(key=lambda m: (m.is_parked, m.occurred_on_utc, m.id), reverse=True)
    return messages[:MAX_FAILED_LISTED]


async def retry_failed_message(outboxes: Sequence[OutboxProcessor], module_name: str, message_id: UUID) -> bool:
    """Retries a failed message of the named module (case-insensitive); False when either is unknown."""
    outbox = next((o for o in outboxes if o.module_name.lower() == module_name.lower()), None)
    return outbox is not None and await outbox.retry_failed(message_id)
