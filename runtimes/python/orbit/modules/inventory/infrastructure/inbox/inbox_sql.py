from __future__ import annotations

from orbit.common.infrastructure import InboxSql

INVENTORY_INBOX_SQL = InboxSql(
    check_consumer=(
        "SELECT 1 FROM inventory.inbox_message_consumers WHERE inbox_message_id = %s "
        "AND (name = %s OR name = %s OR name LIKE %s)"
    ),
    insert_message=(
        "INSERT INTO inventory.inbox_messages (id, type, content, occurred_on_utc, processed_on_utc) "
        "VALUES (%s, %s, %s::jsonb, %s, %s) ON CONFLICT (id) DO NOTHING"
    ),
    insert_consumer=(
        "INSERT INTO inventory.inbox_message_consumers (inbox_message_id, name) "
        "VALUES (%s, %s) ON CONFLICT DO NOTHING"
    ),
)
