package database

import (
	"context"

	"github.com/jackc/pgx/v5/pgxpool"
)

const SchemaName = "users"

const usersMigrationDDL = `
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

INSERT INTO users.permissions (code) VALUES
    ('users:read'),
    ('users:modify'),
    ('catalog:read'),
    ('catalog:modify'),
    ('inventory:read'),
    ('inventory:modify'),
    ('orders:read'),
    ('orders:create'),
    ('orders:manage'),
    ('shipments:read'),
    ('shipments:manage'),
    ('system:read')
ON CONFLICT DO NOTHING;

INSERT INTO users.roles (name) VALUES
    ('Admin'),
    ('CatalogManager'),
    ('WarehouseOperator'),
    ('Customer')
ON CONFLICT DO NOTHING;

INSERT INTO users.role_permissions (role_name, permission_code) VALUES
    ('Admin', 'users:read'),
    ('Admin', 'users:modify'),
    ('Admin', 'catalog:read'),
    ('Admin', 'catalog:modify'),
    ('Admin', 'inventory:read'),
    ('Admin', 'inventory:modify'),
    ('Admin', 'orders:read'),
    ('Admin', 'orders:create'),
    ('Admin', 'orders:manage'),
    ('Admin', 'shipments:read'),
    ('Admin', 'shipments:manage'),
    ('Admin', 'system:read'),
    ('CatalogManager', 'users:read'),
    ('CatalogManager', 'catalog:read'),
    ('CatalogManager', 'catalog:modify'),
    ('CatalogManager', 'inventory:read'),
    ('CatalogManager', 'orders:read'),
    ('CatalogManager', 'system:read'),
    ('WarehouseOperator', 'users:read'),
    ('WarehouseOperator', 'catalog:read'),
    ('WarehouseOperator', 'inventory:read'),
    ('WarehouseOperator', 'inventory:modify'),
    ('WarehouseOperator', 'orders:read'),
    ('WarehouseOperator', 'shipments:read'),
    ('WarehouseOperator', 'shipments:manage'),
    ('WarehouseOperator', 'system:read'),
    ('Customer', 'users:read'),
    ('Customer', 'catalog:read'),
    ('Customer', 'inventory:read'),
    ('Customer', 'orders:read'),
    ('Customer', 'orders:create'),
    ('Customer', 'shipments:read')
ON CONFLICT DO NOTHING;

-- 20261206083815_OutboxRetries: bounded outbox retries with a backoff timestamp.
ALTER TABLE users.outbox_messages ADD COLUMN IF NOT EXISTS attempt_count integer NOT NULL DEFAULT 0;
ALTER TABLE users.outbox_messages ADD COLUMN IF NOT EXISTS next_attempt_on_utc timestamptz NULL;
INSERT INTO users.permissions (code) VALUES ('system:manage') ON CONFLICT DO NOTHING;
INSERT INTO users.role_permissions (role_name, permission_code) VALUES ('Admin', 'system:manage') ON CONFLICT DO NOTHING;

INSERT INTO users.schema_migrations (version)
VALUES ('20261202105234_InitialCreate'), ('20261206083815_OutboxRetries')
ON CONFLICT DO NOTHING;
`

func Migrate(ctx context.Context, pool *pgxpool.Pool) error {
	_, err := pool.Exec(ctx, usersMigrationDDL)
	return err
}
