from __future__ import annotations

from typing import Any

SHIPMENTS_MIGRATION_DDL = """
CREATE SCHEMA IF NOT EXISTS shipments;

CREATE TABLE IF NOT EXISTS shipments.cancelled_orders (order_id uuid PRIMARY KEY);
CREATE TABLE IF NOT EXISTS shipments.schema_migrations (
    version varchar(150) PRIMARY KEY,
    applied_at_utc timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS shipments.outbox_messages (
    id uuid PRIMARY KEY,
    type varchar(300) NOT NULL,
    content jsonb NOT NULL,
    trace_parent varchar(128) NULL,
    occurred_on_utc timestamptz NOT NULL,
    processed_on_utc timestamptz NULL,
    error varchar(2000) NULL
);
CREATE INDEX IF NOT EXISTS ix_outbox_messages_processed_on_utc_occurred_on_utc
    ON shipments.outbox_messages (processed_on_utc, occurred_on_utc);

CREATE TABLE IF NOT EXISTS shipments.outbox_message_consumers (
    outbox_message_id uuid NOT NULL,
    name varchar(500) NOT NULL,
    PRIMARY KEY (outbox_message_id, name)
);

CREATE TABLE IF NOT EXISTS shipments.inbox_messages (
    id uuid PRIMARY KEY,
    type varchar(300) NOT NULL,
    content jsonb NOT NULL,
    occurred_on_utc timestamptz NOT NULL,
    processed_on_utc timestamptz NOT NULL
);

CREATE TABLE IF NOT EXISTS shipments.inbox_message_consumers (
    inbox_message_id uuid NOT NULL,
    name varchar(500) NOT NULL,
    PRIMARY KEY (inbox_message_id, name)
);

CREATE TABLE IF NOT EXISTS shipments.shipments (
    id uuid PRIMARY KEY,
    shipment_number varchar(40) NOT NULL,
    order_id uuid NOT NULL,
    order_number varchar(40) NOT NULL,
    recipient_name varchar(200) NOT NULL,
    shipping_street varchar(250) NOT NULL,
    shipping_city varchar(100) NOT NULL,
    shipping_country varchar(100) NOT NULL,
    shipping_postal_code varchar(30) NOT NULL,
    status varchar(30) NOT NULL,
    carrier varchar(80) NULL,
    tracking_code varchar(80) NULL,
    created_at_utc timestamptz NOT NULL,
    updated_at_utc timestamptz NOT NULL,
    dispatched_at_utc timestamptz NULL,
    delivered_at_utc timestamptz NULL
);
ALTER TABLE shipments.shipments ADD COLUMN IF NOT EXISTS customer_id uuid;
DROP INDEX IF EXISTS shipments.ix_shipments_customer_id;
CREATE INDEX IF NOT EXISTS ix_shipments_customer_id_created_at_utc ON shipments.shipments (customer_id, created_at_utc);
CREATE UNIQUE INDEX IF NOT EXISTS ix_shipments_shipment_number ON shipments.shipments (shipment_number);
CREATE UNIQUE INDEX IF NOT EXISTS ix_shipments_order_id ON shipments.shipments (order_id);
CREATE INDEX IF NOT EXISTS ix_shipments_status ON shipments.shipments (status);

CREATE TABLE IF NOT EXISTS shipments.shipment_items (
    id uuid PRIMARY KEY,
    shipment_id uuid NOT NULL REFERENCES shipments.shipments(id) ON DELETE CASCADE,
    product_id uuid NOT NULL,
    sku varchar(40) NOT NULL,
    product_name varchar(200) NOT NULL,
    quantity integer NOT NULL
);
CREATE INDEX IF NOT EXISTS ix_shipment_items_shipment_id ON shipments.shipment_items (shipment_id);
"""

_RECORD_MIGRATION_SQL = "INSERT INTO shipments.schema_migrations (version) VALUES (%s) ON CONFLICT (version) DO NOTHING"


# 20261206083833_OutboxRetries: bounded outbox retries with a backoff timestamp.
_OUTBOX_RETRIES_DDL = """
ALTER TABLE shipments.outbox_messages ADD COLUMN IF NOT EXISTS attempt_count integer NOT NULL DEFAULT 0;
ALTER TABLE shipments.outbox_messages ADD COLUMN IF NOT EXISTS next_attempt_on_utc timestamptz NULL;
"""


async def apply_shipments_migrations(pool: Any) -> None:
    async with pool.connection() as conn, conn.transaction(), conn.cursor() as cur:
        await cur.execute(SHIPMENTS_MIGRATION_DDL)
        await cur.execute(_RECORD_MIGRATION_SQL, ("20261202105313_InitialCreate",))
        await cur.execute(_OUTBOX_RETRIES_DDL)
        await cur.execute(_RECORD_MIGRATION_SQL, ("20261206083833_OutboxRetries",))
