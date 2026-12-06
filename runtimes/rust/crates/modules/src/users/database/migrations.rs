use crate::users::domain::permissions;
use sqlx::PgPool;

/// The schema this module owns; every table it touches lives here.
pub(crate) const SCHEMA: &str = "users";

const MIGRATION_STATEMENTS: &[&str] = &[
    "CREATE SCHEMA IF NOT EXISTS users",
    r#"CREATE TABLE IF NOT EXISTS users.schema_migrations (
        version varchar(150) PRIMARY KEY,
        applied_at_utc timestamptz NOT NULL DEFAULT now()
    )"#,
    r#"CREATE TABLE IF NOT EXISTS users.outbox_messages (
        id uuid PRIMARY KEY,
        type varchar(300) NOT NULL,
        content jsonb NOT NULL,
        trace_parent varchar(128) NULL,
        occurred_on_utc timestamptz NOT NULL,
        processed_on_utc timestamptz NULL,
        error varchar(2000) NULL
    )"#,
    r#"CREATE INDEX IF NOT EXISTS ix_outbox_messages_processed_on_utc_occurred_on_utc
        ON users.outbox_messages (processed_on_utc, occurred_on_utc)"#,
    r#"CREATE TABLE IF NOT EXISTS users.outbox_message_consumers (
        outbox_message_id uuid NOT NULL,
        name varchar(500) NOT NULL,
        PRIMARY KEY (outbox_message_id, name)
    )"#,
    r#"CREATE TABLE IF NOT EXISTS users.inbox_messages (
        id uuid PRIMARY KEY,
        type varchar(300) NOT NULL,
        content jsonb NOT NULL,
        occurred_on_utc timestamptz NOT NULL,
        processed_on_utc timestamptz NOT NULL
    )"#,
    r#"CREATE TABLE IF NOT EXISTS users.inbox_message_consumers (
        inbox_message_id uuid NOT NULL,
        name varchar(500) NOT NULL,
        PRIMARY KEY (inbox_message_id, name)
    )"#,
    r#"CREATE TABLE IF NOT EXISTS users.permissions (
        code varchar(100) PRIMARY KEY
    )"#,
    r#"CREATE TABLE IF NOT EXISTS users.roles (
        name varchar(50) PRIMARY KEY
    )"#,
    r#"CREATE TABLE IF NOT EXISTS users.role_permissions (
        role_name varchar(50) NOT NULL REFERENCES users.roles(name) ON DELETE CASCADE,
        permission_code varchar(100) NOT NULL REFERENCES users.permissions(code) ON DELETE CASCADE,
        PRIMARY KEY (role_name, permission_code)
    )"#,
    "CREATE INDEX IF NOT EXISTS ix_role_permissions_permission_code ON users.role_permissions (permission_code)",
    r#"CREATE TABLE IF NOT EXISTS users.users (
        id uuid PRIMARY KEY,
        email varchar(256) NOT NULL,
        first_name varchar(100) NOT NULL,
        last_name varchar(100) NOT NULL,
        password_hash varchar(512) NULL,
        identity_id varchar(128) NOT NULL,
        is_active boolean NOT NULL,
        created_at_utc timestamptz NOT NULL
    )"#,
    "CREATE UNIQUE INDEX IF NOT EXISTS ix_users_email ON users.users (email)",
    "CREATE UNIQUE INDEX IF NOT EXISTS ix_users_identity_id ON users.users (identity_id)",
    r#"CREATE TABLE IF NOT EXISTS users.user_roles (
        user_id uuid NOT NULL REFERENCES users.users(id) ON DELETE CASCADE,
        role_name varchar(50) NOT NULL REFERENCES users.roles(name) ON DELETE CASCADE,
        PRIMARY KEY (user_id, role_name)
    )"#,
    "CREATE INDEX IF NOT EXISTS ix_user_roles_role_name ON users.user_roles (role_name)",
    // 20261206083815_OutboxRetries: bounded outbox retries with a backoff timestamp.
    "ALTER TABLE users.outbox_messages ADD COLUMN IF NOT EXISTS attempt_count integer NOT NULL DEFAULT 0",
    "ALTER TABLE users.outbox_messages ADD COLUMN IF NOT EXISTS next_attempt_on_utc timestamptz NULL",
];

pub async fn migrate_users_schema(pool: &PgPool) -> Result<(), String> {
    for stmt in MIGRATION_STATEMENTS {
        sqlx::query(stmt)
            .execute(pool)
            .await
            .map_err(|e| format!("Users DDL failed: {e}"))?;
    }

    let all_permissions = [
        permissions::GET_USER,
        permissions::MODIFY_USER,
        permissions::READ_CATALOG,
        permissions::MODIFY_CATALOG,
        permissions::READ_INVENTORY,
        permissions::MODIFY_INVENTORY,
        permissions::READ_ORDERS,
        permissions::CREATE_ORDERS,
        permissions::MANAGE_ORDERS,
        permissions::READ_SHIPMENTS,
        permissions::MANAGE_SHIPMENTS,
        permissions::READ_SYSTEM,
        permissions::MANAGE_SYSTEM,
    ];
    for code in all_permissions {
        sqlx::query(
            "INSERT INTO users.permissions (code) VALUES ($1) ON CONFLICT (code) DO NOTHING",
        )
        .bind(code)
        .execute(pool)
        .await
        .map_err(|e| format!("Users permission seed failed: {e}"))?;
    }

    for role in ["Admin", "CatalogManager", "WarehouseOperator", "Customer"] {
        sqlx::query("INSERT INTO users.roles (name) VALUES ($1) ON CONFLICT (name) DO NOTHING")
            .bind(role)
            .execute(pool)
            .await
            .map_err(|e| format!("Users role seed failed: {e}"))?;
    }

    let role_grants: &[(&str, &[&str])] = &[
        ("Admin", &all_permissions),
        (
            "CatalogManager",
            &[
                permissions::GET_USER,
                permissions::READ_CATALOG,
                permissions::MODIFY_CATALOG,
                permissions::READ_INVENTORY,
                permissions::READ_ORDERS,
                permissions::READ_SYSTEM,
            ],
        ),
        (
            "WarehouseOperator",
            &[
                permissions::GET_USER,
                permissions::READ_CATALOG,
                permissions::READ_INVENTORY,
                permissions::MODIFY_INVENTORY,
                permissions::READ_ORDERS,
                permissions::READ_SHIPMENTS,
                permissions::MANAGE_SHIPMENTS,
                permissions::READ_SYSTEM,
            ],
        ),
        (
            "Customer",
            &[
                permissions::GET_USER,
                permissions::READ_CATALOG,
                permissions::READ_INVENTORY,
                permissions::READ_ORDERS,
                permissions::CREATE_ORDERS,
                permissions::READ_SHIPMENTS,
            ],
        ),
    ];

    for (role_name, perms) in role_grants {
        for perm in *perms {
            sqlx::query(
                "INSERT INTO users.role_permissions (role_name, permission_code) VALUES ($1, $2) ON CONFLICT (role_name, permission_code) DO NOTHING",
            )
            .bind(*role_name)
            .bind(*perm)
            .execute(pool)
            .await
            .map_err(|e| format!("Users role_permissions seed failed: {e}"))?;
        }
    }

    sqlx::query(
        "INSERT INTO users.schema_migrations (version) VALUES ('20261202105234_InitialCreate'), ('20261206083815_OutboxRetries') ON CONFLICT (version) DO NOTHING",
    )
    .execute(pool)
    .await
    .map_err(|e| format!("Users schema_migrations insert failed: {e}"))?;

    Ok(())
}
