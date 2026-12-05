from __future__ import annotations

from modular_monolith.common.infrastructure import OutboxSql

INVENTORY_OUTBOX_SQL = OutboxSql(
    insert_message=(
        "INSERT INTO inventory.outbox_messages "
        "(id, type, content, trace_parent, occurred_on_utc, processed_on_utc, error) "
        "VALUES (%s, %s, %s::jsonb, %s, %s, NULL, NULL)"
    ),
    fetch_unprocessed=(
        "SELECT id, type, content, trace_parent, occurred_on_utc "
        "FROM inventory.outbox_messages "
        "WHERE (processed_on_utc IS NULL OR error IS NOT NULL) AND id <> ALL(%s::uuid[]) "
        "ORDER BY (error IS NOT NULL), occurred_on_utc, id LIMIT %s FOR UPDATE SKIP LOCKED"
    ),
    check_consumer="SELECT 1 FROM inventory.outbox_message_consumers WHERE outbox_message_id = %s AND name = %s",
    insert_consumer=(
        "INSERT INTO inventory.outbox_message_consumers (outbox_message_id, name) "
        "VALUES (%s, %s) ON CONFLICT (outbox_message_id, name) DO NOTHING"
    ),
    mark_processed="UPDATE inventory.outbox_messages SET processed_on_utc = %s, error = %s WHERE id = %s",
)
