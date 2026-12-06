from __future__ import annotations

from typing import Any

from modular_monolith.modules.users.domain import Permission

USERS_MIGRATION_DDL = """
CREATE SCHEMA IF NOT EXISTS users;

CREATE TABLE IF NOT EXISTS users.schema_migrations (
    version varchar(150) PRIMARY KEY,
    applied_at_utc timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS users.outbox_messages (
    id uuid PRIMARY KEY,
    type varchar(300) NOT NULL,
    content jsonb NOT NULL,
    trace_parent varchar(128) NULL,
    occurred_on_utc timestamptz NOT NULL,
    processed_on_utc timestamptz NULL,
    error varchar(2000) NULL
);
CREATE INDEX IF NOT EXISTS ix_outbox_messages_processed_on_utc_occurred_on_utc
    ON users.outbox_messages (processed_on_utc, occurred_on_utc);

CREATE TABLE IF NOT EXISTS users.outbox_message_consumers (
    outbox_message_id uuid NOT NULL,
    name varchar(500) NOT NULL,
    PRIMARY KEY (outbox_message_id, name)
);

CREATE TABLE IF NOT EXISTS users.inbox_messages (
    id uuid PRIMARY KEY,
    type varchar(300) NOT NULL,
    content jsonb NOT NULL,
    occurred_on_utc timestamptz NOT NULL,
    processed_on_utc timestamptz NOT NULL
);

CREATE TABLE IF NOT EXISTS users.inbox_message_consumers (
    inbox_message_id uuid NOT NULL,
    name varchar(500) NOT NULL,
    PRIMARY KEY (inbox_message_id, name)
);

CREATE TABLE IF NOT EXISTS users.permissions (
    code varchar(100) PRIMARY KEY
);

CREATE TABLE IF NOT EXISTS users.roles (
    name varchar(50) PRIMARY KEY
);

CREATE TABLE IF NOT EXISTS users.role_permissions (
    role_name varchar(50) NOT NULL REFERENCES users.roles(name) ON DELETE CASCADE,
    permission_code varchar(100) NOT NULL REFERENCES users.permissions(code) ON DELETE CASCADE,
    PRIMARY KEY (role_name, permission_code)
);
CREATE INDEX IF NOT EXISTS ix_role_permissions_permission_code ON users.role_permissions (permission_code);

CREATE TABLE IF NOT EXISTS users.users (
    id uuid PRIMARY KEY,
    email varchar(256) NOT NULL,
    first_name varchar(100) NOT NULL,
    last_name varchar(100) NOT NULL,
    password_hash varchar(512) NULL,
    identity_id varchar(128) NOT NULL,
    is_active boolean NOT NULL,
    created_at_utc timestamptz NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS ix_users_email ON users.users (email);
CREATE UNIQUE INDEX IF NOT EXISTS ix_users_identity_id ON users.users (identity_id);

CREATE TABLE IF NOT EXISTS users.user_roles (
    user_id uuid NOT NULL REFERENCES users.users(id) ON DELETE CASCADE,
    role_name varchar(50) NOT NULL REFERENCES users.roles(name) ON DELETE CASCADE,
    PRIMARY KEY (user_id, role_name)
);
CREATE INDEX IF NOT EXISTS ix_user_roles_role_name ON users.user_roles (role_name);
"""

_INSERT_PERMISSION_SQL = "INSERT INTO users.permissions (code) VALUES (%s) ON CONFLICT (code) DO NOTHING"
_INSERT_ROLE_SQL = "INSERT INTO users.roles (name) VALUES (%s) ON CONFLICT (name) DO NOTHING"
_INSERT_ROLE_PERM_SQL = (
    "INSERT INTO users.role_permissions (role_name, permission_code) "
    "VALUES (%s, %s) ON CONFLICT (role_name, permission_code) DO NOTHING"
)
_RECORD_MIGRATION_SQL = "INSERT INTO users.schema_migrations (version) VALUES (%s) ON CONFLICT (version) DO NOTHING"

_ROLE_GRANTS: dict[str, tuple[str, ...]] = {
    "Admin": Permission.ALL,
    "CatalogManager": (
        Permission.GET_USER,
        Permission.READ_CATALOG,
        Permission.MODIFY_CATALOG,
        Permission.READ_INVENTORY,
        Permission.READ_ORDERS,
        Permission.READ_SYSTEM,
    ),
    "WarehouseOperator": (
        Permission.GET_USER,
        Permission.READ_CATALOG,
        Permission.READ_INVENTORY,
        Permission.MODIFY_INVENTORY,
        Permission.READ_ORDERS,
        Permission.READ_SHIPMENTS,
        Permission.MANAGE_SHIPMENTS,
        Permission.READ_SYSTEM,
    ),
    "Customer": (
        Permission.GET_USER,
        Permission.READ_CATALOG,
        Permission.READ_INVENTORY,
        Permission.READ_ORDERS,
        Permission.CREATE_ORDERS,
        Permission.READ_SHIPMENTS,
    ),
}


# 20261206083815_OutboxRetries: bounded outbox retries with a backoff timestamp.
_OUTBOX_RETRIES_DDL = """
ALTER TABLE users.outbox_messages ADD COLUMN IF NOT EXISTS attempt_count integer NOT NULL DEFAULT 0;
ALTER TABLE users.outbox_messages ADD COLUMN IF NOT EXISTS next_attempt_on_utc timestamptz NULL;
"""


async def apply_users_migrations(pool: Any) -> None:
    async with pool.connection() as conn, conn.transaction(), conn.cursor() as cur:
        await cur.execute(USERS_MIGRATION_DDL)
        for perm in Permission.ALL:
            await cur.execute(_INSERT_PERMISSION_SQL, (perm,))
        for role_name, perms in _ROLE_GRANTS.items():
            await cur.execute(_INSERT_ROLE_SQL, (role_name,))
            for perm in perms:
                await cur.execute(_INSERT_ROLE_PERM_SQL, (role_name, perm))
        await cur.execute(_RECORD_MIGRATION_SQL, ("20261202105234_InitialCreate",))
        await cur.execute(_OUTBOX_RETRIES_DDL)
        await cur.execute(_RECORD_MIGRATION_SQL, ("20261206083815_OutboxRetries",))
