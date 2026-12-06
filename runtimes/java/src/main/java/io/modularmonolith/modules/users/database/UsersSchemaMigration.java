package io.modularmonolith.modules.users.database;

import io.modularmonolith.common.infrastructure.ModuleMessagingSql;
import io.modularmonolith.common.infrastructure.ModuleSchemaMigration;
import io.modularmonolith.modules.users.domain.users.Permission;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;

public final class UsersSchemaMigration implements ModuleSchemaMigration {
    public static final ModuleMessagingSql MESSAGING_SQL = new ModuleMessagingSql(
            "INSERT INTO users.outbox_messages (id, type, content, trace_parent, occurred_on_utc) VALUES (?, ?, CAST(? AS jsonb), ?, ?)",
            "SELECT id, type, content, trace_parent, occurred_on_utc FROM users.outbox_messages WHERE (processed_on_utc IS NULL OR error IS NOT NULL) AND id <> ALL(CAST(? AS uuid[])) ORDER BY occurred_on_utc, id LIMIT ?",
            "SELECT EXISTS(SELECT 1 FROM users.outbox_message_consumers WHERE outbox_message_id = ? AND name = ?)",
            "INSERT INTO users.outbox_message_consumers (outbox_message_id, name) VALUES (?, ?) ON CONFLICT DO NOTHING",
            "UPDATE users.outbox_messages SET processed_on_utc = ?, error = ? WHERE id = ? AND (processed_on_utc IS NULL OR error IS NOT NULL)",
            "INSERT INTO users.inbox_message_consumers (inbox_message_id, name) SELECT ?, ? WHERE NOT EXISTS (SELECT 1 FROM users.inbox_message_consumers WHERE inbox_message_id = ? AND (name = ? OR name LIKE ?)) ON CONFLICT (inbox_message_id, name) DO NOTHING",
            "INSERT INTO users.inbox_messages (id, type, content, occurred_on_utc, processed_on_utc) VALUES (?, ?, CAST(? AS jsonb), ?, ?) ON CONFLICT (id) DO NOTHING");

    private final JdbcTemplate jdbc;

    public UsersSchemaMigration(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public String moduleName() {
        return "Users";
    }

    @Override
    public String schemaName() {
        return "users";
    }

    @Override
    public void migrate() {
        List<String> ddl = List.of(
                "CREATE SCHEMA IF NOT EXISTS users",
                "CREATE TABLE IF NOT EXISTS users.schema_migrations (version varchar(150) PRIMARY KEY, applied_at_utc timestamptz NOT NULL DEFAULT now())",
                "CREATE TABLE IF NOT EXISTS users.outbox_messages (id uuid PRIMARY KEY, type varchar(300) NOT NULL, content jsonb NOT NULL, trace_parent varchar(128) NULL, occurred_on_utc timestamptz NOT NULL, processed_on_utc timestamptz NULL, error varchar(2000) NULL)",
                "CREATE INDEX IF NOT EXISTS ix_outbox_messages_processed_on_utc_occurred_on_utc ON users.outbox_messages (processed_on_utc, occurred_on_utc)",
                "CREATE TABLE IF NOT EXISTS users.outbox_message_consumers (outbox_message_id uuid NOT NULL, name varchar(500) NOT NULL, PRIMARY KEY (outbox_message_id, name))",
                "CREATE TABLE IF NOT EXISTS users.inbox_messages (id uuid PRIMARY KEY, type varchar(300) NOT NULL, content jsonb NOT NULL, occurred_on_utc timestamptz NOT NULL, processed_on_utc timestamptz NOT NULL)",
                "CREATE TABLE IF NOT EXISTS users.inbox_message_consumers (inbox_message_id uuid NOT NULL, name varchar(500) NOT NULL, PRIMARY KEY (inbox_message_id, name))",
                "CREATE TABLE IF NOT EXISTS users.permissions (code varchar(100) PRIMARY KEY)",
                "CREATE TABLE IF NOT EXISTS users.roles (name varchar(50) PRIMARY KEY)",
                "CREATE TABLE IF NOT EXISTS users.role_permissions (role_name varchar(50) NOT NULL REFERENCES users.roles(name) ON DELETE CASCADE, permission_code varchar(100) NOT NULL REFERENCES users.permissions(code) ON DELETE CASCADE, PRIMARY KEY (role_name, permission_code))",
                "CREATE INDEX IF NOT EXISTS ix_role_permissions_permission_code ON users.role_permissions (permission_code)",
                "CREATE TABLE IF NOT EXISTS users.users (id uuid PRIMARY KEY, email varchar(256) NOT NULL, first_name varchar(100) NOT NULL, last_name varchar(100) NOT NULL, password_hash varchar(512) NULL, identity_id varchar(128) NOT NULL, is_active boolean NOT NULL, created_at_utc timestamptz NOT NULL)",
                "CREATE UNIQUE INDEX IF NOT EXISTS ix_users_email ON users.users (email)",
                "CREATE UNIQUE INDEX IF NOT EXISTS ix_users_identity_id ON users.users (identity_id)",
                "CREATE TABLE IF NOT EXISTS users.user_roles (user_id uuid NOT NULL REFERENCES users.users(id) ON DELETE CASCADE, role_name varchar(50) NOT NULL REFERENCES users.roles(name) ON DELETE CASCADE, PRIMARY KEY (user_id, role_name))",
                "CREATE INDEX IF NOT EXISTS ix_user_roles_role_name ON users.user_roles (role_name)");

        for (String stmt : ddl) {
            jdbc.execute(stmt);
        }

        for (Permission p : Permission.ALL) {
            jdbc.update("INSERT INTO users.permissions (code) VALUES (?) ON CONFLICT DO NOTHING", p.code());
        }

        Map<String, List<String>> roleGrants = Map.of(
                "Admin", Permission.ALL.stream().map(Permission::code).toList(),
                "CatalogManager", List.of("users:read", "catalog:read", "catalog:modify", "inventory:read", "orders:read", "system:read"),
                "WarehouseOperator", List.of("users:read", "catalog:read", "inventory:read", "inventory:modify", "orders:read", "shipments:read", "shipments:manage", "system:read"),
                "Customer", List.of("users:read", "catalog:read", "inventory:read", "orders:read", "orders:create", "shipments:read"));

        for (Map.Entry<String, List<String>> entry : roleGrants.entrySet()) {
            jdbc.update("INSERT INTO users.roles (name) VALUES (?) ON CONFLICT DO NOTHING", entry.getKey());
            for (String perm : entry.getValue()) {
                jdbc.update(
                        "INSERT INTO users.role_permissions (role_name, permission_code) VALUES (?, ?) ON CONFLICT DO NOTHING",
                        entry.getKey(),
                        perm);
            }
        }

        jdbc.update("INSERT INTO users.schema_migrations (version) VALUES (?) ON CONFLICT DO NOTHING", "20261202_init_users");
    }
}
