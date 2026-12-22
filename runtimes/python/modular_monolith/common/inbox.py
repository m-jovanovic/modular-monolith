"""Idempotent integration event consumers.

Claim-first: the handler's transaction first inserts the consumer receipt into
`<schema>.inbox_message_consumers` with ON CONFLICT DO NOTHING, and records the message in the same statement
when the receipt is new. No new receipt means another delivery already handled the event, so it is skipped.
The primary key is the lock: a concurrent duplicate blocks on the insert until the first transaction commits
(then skips) or rolls back (then runs)."""

from __future__ import annotations

import json
from collections.abc import Awaitable, Callable

from modular_monolith.common.database import ModuleDatabase, qualified_table
from modular_monolith.common.event_bus.events import E, build_topic_name
from modular_monolith.common.event_bus.subscriptions import Subscriptions
from modular_monolith.common.serialization import encode


def idempotent(
    db: ModuleDatabase,
    consumer_name: str,
    handler: Callable[[E], Awaitable[None]],
) -> Callable[[E], Awaitable[None]]:
    consumers = qualified_table(db.schema_name, "inbox_message_consumers")
    messages = qualified_table(db.schema_name, "inbox_messages")
    claim = (
        f"WITH claim AS (INSERT INTO {consumers} (inbox_message_id, name) VALUES (%s, %s) "
        "ON CONFLICT DO NOTHING RETURNING inbox_message_id), "
        f"record AS (INSERT INTO {messages} (id, type, content, occurred_on_utc, processed_on_utc) "
        "SELECT inbox_message_id, %s::text, %s::jsonb, %s::timestamptz, now() FROM claim "
        "ON CONFLICT (id) DO NOTHING) SELECT inbox_message_id FROM claim"
    )

    async def _handle(event: E) -> None:
        async with db.transaction_scope() as scope:
            cur = await scope.conn.execute(
                claim,
                (
                    event.id,
                    consumer_name,
                    build_topic_name(type(event)),
                    json.dumps(encode(event)),
                    event.occurred_on_utc,
                ),
            )
            if await cur.fetchone() is None:
                return
            await handler(event)
            await db.save_changes()

    return _handle


def subscribe_idempotent(
    subscriptions: Subscriptions,
    db: ModuleDatabase,
    event_type: type[E],
    name: str,
    handler_type_name: str,
    handler: Callable[[E], Awaitable[None]],
) -> None:
    """Subscribes `handler` under `name`; the subscription name doubles as the consumer receipt."""
    subscriptions.subscribe(event_type, name, handler_type_name, idempotent(db, name, handler))
