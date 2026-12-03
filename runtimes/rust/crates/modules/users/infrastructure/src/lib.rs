use std::collections::HashMap;
use std::sync::atomic::Ordering;
use std::sync::Arc;

use async_trait::async_trait;
use chrono::{DateTime, Utc};
use orbit_common_application::{
    CacheService, DateTimeProvider, EventBus, ExternalIdentityInfo, PermissionService,
    PermissionsResponse, SpanSink,
};
use orbit_common_domain::{AppError, DomainEventEnvelope, OrbitResult};
use orbit_common_infrastructure::{
    define_module_messaging_sql, hash_password_pbkdf2, insert_outbox_events_in_tx,
    issue_hs256_jwt, spawn_module_outbox_processor, try_active_module_tx, verify_password_pbkdf2,
    AuthConfig, ModuleMessagingSql, ModuleOutboxDispatcher, OutboxActivityTracker,
    OutboxWakeupSignal, RegisteredModuleSchema,
};
use orbit_users_application::{
    JwtTokenProvider, PasswordHasher, ProvisionExternalUserCommand, UserResponse, UsersModuleApi,
    UsersReadRepository, UsersRepository,
};
use orbit_users_domain::{
    permissions, Role, User, UserProfileUpdatedDomainEvent, UserRegisteredDomainEvent,
};
use sqlx::{PgPool, Row};
use tokio::task::JoinHandle;
use uuid::Uuid;

const MESSAGING_SQL: ModuleMessagingSql =
    define_module_messaging_sql!("users", "UsersDbContext");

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
    ];
    for code in all_permissions {
        sqlx::query("INSERT INTO users.permissions (code) VALUES ($1) ON CONFLICT (code) DO NOTHING")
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
        "INSERT INTO users.schema_migrations (version) VALUES ('20261202105234_InitialCreate') ON CONFLICT (version) DO NOTHING",
    )
    .execute(pool)
    .await
    .map_err(|e| format!("Users schema_migrations insert failed: {e}"))?;

    Ok(())
}

struct Pbkdf2PasswordHasher;

impl PasswordHasher for Pbkdf2PasswordHasher {
    fn hash(&self, password: &str) -> String {
        hash_password_pbkdf2(password)
    }

    fn verify(&self, password: &str, encoded_hash: &str) -> bool {
        verify_password_pbkdf2(password, encoded_hash)
    }
}

struct Hs256JwtTokenProvider {
    config: AuthConfig,
}

impl JwtTokenProvider for Hs256JwtTokenProvider {
    fn create_token(
        &self,
        user_id: Uuid,
        identity_id: &str,
        email: &str,
        roles: &[String],
    ) -> OrbitResult<String> {
        issue_hs256_jwt(&self.config, user_id, identity_id, email, roles)
    }
}

struct PgUsersRepository {
    pool: PgPool,
    wakeup: OutboxWakeupSignal,
}

impl PgUsersRepository {
    async fn load_roles(&self, user_id: Uuid) -> OrbitResult<Vec<Role>> {
        let rows = sqlx::query(
            "SELECT role_name FROM users.user_roles WHERE user_id = $1 ORDER BY role_name ASC",
        )
        .bind(user_id)
        .fetch_all(&self.pool)
        .await
        .map_err(|e| AppError::failure("Users.DbError", e.to_string()))?;

        Ok(rows
            .into_iter()
            .filter_map(|r| Role::from_name(&r.get::<String, _>("role_name")))
            .collect())
    }
}

#[async_trait]
impl UsersRepository for PgUsersRepository {
    async fn get_by_id(&self, id: Uuid) -> OrbitResult<Option<User>> {
        let row_opt = sqlx::query(
            "SELECT id, email, first_name, last_name, password_hash, identity_id, is_active, created_at_utc FROM users.users WHERE id = $1",
        )
        .bind(id)
        .fetch_optional(&self.pool)
        .await
        .map_err(|e| AppError::failure("Users.DbError", e.to_string()))?;

        let Some(row) = row_opt else {
            return Ok(None);
        };
        let roles = self.load_roles(id).await?;
        Ok(Some(User::rehydrate(
            row.get("id"),
            row.get("email"),
            row.get("first_name"),
            row.get("last_name"),
            row.get("password_hash"),
            row.get("identity_id"),
            row.get("is_active"),
            row.get("created_at_utc"),
            roles,
        )))
    }

    async fn get_by_identity_id(&self, identity_id: &str) -> OrbitResult<Option<User>> {
        let row_opt = sqlx::query(
            "SELECT id, email, first_name, last_name, password_hash, identity_id, is_active, created_at_utc FROM users.users WHERE identity_id = $1",
        )
        .bind(identity_id)
        .fetch_optional(&self.pool)
        .await
        .map_err(|e| AppError::failure("Users.DbError", e.to_string()))?;

        let Some(row) = row_opt else {
            return Ok(None);
        };
        let id: Uuid = row.get("id");
        let roles = self.load_roles(id).await?;
        Ok(Some(User::rehydrate(
            id,
            row.get("email"),
            row.get("first_name"),
            row.get("last_name"),
            row.get("password_hash"),
            row.get("identity_id"),
            row.get("is_active"),
            row.get("created_at_utc"),
            roles,
        )))
    }

    async fn get_by_email(&self, email: &str) -> OrbitResult<Option<User>> {
        let row_opt = sqlx::query(
            "SELECT id, email, first_name, last_name, password_hash, identity_id, is_active, created_at_utc FROM users.users WHERE email = $1",
        )
        .bind(email)
        .fetch_optional(&self.pool)
        .await
        .map_err(|e| AppError::failure("Users.DbError", e.to_string()))?;

        let Some(row) = row_opt else {
            return Ok(None);
        };
        let id: Uuid = row.get("id");
        let roles = self.load_roles(id).await?;
        Ok(Some(User::rehydrate(
            id,
            row.get("email"),
            row.get("first_name"),
            row.get("last_name"),
            row.get("password_hash"),
            row.get("identity_id"),
            row.get("is_active"),
            row.get("created_at_utc"),
            roles,
        )))
    }

    async fn exists_by_email(&self, email: &str) -> OrbitResult<bool> {
        sqlx::query_scalar("SELECT EXISTS (SELECT 1 FROM users.users WHERE email = $1)")
            .bind(email)
            .fetch_one(&self.pool)
            .await
            .map_err(|e| AppError::failure("Users.DbError", e.to_string()))
    }

    async fn insert(&self, user: &User, events: &[DomainEventEnvelope]) -> OrbitResult<()> {
        if let Some(shared) = try_active_module_tx("users") {
            let mut guard = shared.tx.lock().await;
            let tx = guard
                .as_mut()
                .ok_or_else(|| AppError::failure("Users.TxClosed", "Active tx missing"))?;
            write_user_insert(tx, user).await?;
            if insert_outbox_events_in_tx(tx, &MESSAGING_SQL, events).await? {
                shared.wrote_outbox.store(true, Ordering::SeqCst);
            }
            return Ok(());
        }

        let mut tx = self
            .pool
            .begin()
            .await
            .map_err(|e| AppError::failure("Users.BeginTx", e.to_string()))?;
        write_user_insert(&mut tx, user).await?;
        let wrote = insert_outbox_events_in_tx(&mut tx, &MESSAGING_SQL, events).await?;
        tx.commit()
            .await
            .map_err(|e| AppError::failure("Users.CommitTx", e.to_string()))?;
        if wrote {
            self.wakeup.pulse();
        }
        Ok(())
    }

    async fn update(&self, user: &User, events: &[DomainEventEnvelope]) -> OrbitResult<()> {
        if let Some(shared) = try_active_module_tx("users") {
            let mut guard = shared.tx.lock().await;
            let tx = guard
                .as_mut()
                .ok_or_else(|| AppError::failure("Users.TxClosed", "Active tx missing"))?;
            write_user_update(tx, user).await?;
            if insert_outbox_events_in_tx(tx, &MESSAGING_SQL, events).await? {
                shared.wrote_outbox.store(true, Ordering::SeqCst);
            }
            return Ok(());
        }

        let mut tx = self
            .pool
            .begin()
            .await
            .map_err(|e| AppError::failure("Users.BeginTx", e.to_string()))?;
        write_user_update(&mut tx, user).await?;
        let wrote = insert_outbox_events_in_tx(&mut tx, &MESSAGING_SQL, events).await?;
        tx.commit()
            .await
            .map_err(|e| AppError::failure("Users.CommitTx", e.to_string()))?;
        if wrote {
            self.wakeup.pulse();
        }
        Ok(())
    }
}

async fn write_user_insert(
    tx: &mut sqlx::Transaction<'_, sqlx::Postgres>,
    user: &User,
) -> OrbitResult<()> {
    let res = sqlx::query(
        r#"INSERT INTO users.users (id, email, first_name, last_name, password_hash, identity_id, is_active, created_at_utc)
           VALUES ($1, $2, $3, $4, $5, $6, $7, $8)"#,
    )
    .bind(user.id)
    .bind(&user.email)
    .bind(&user.first_name)
    .bind(&user.last_name)
    .bind(&user.password_hash)
    .bind(&user.identity_id)
    .bind(user.is_active)
    .bind(user.created_at_utc)
    .execute(&mut **tx)
    .await;

    if let Err(err) = res {
        if let Some(db_err) = err.as_database_error() {
            if db_err.code().as_deref() == Some("23505") {
                return Err(orbit_users_domain::UserErrors::email_already_in_use());
            }
        }
        return Err(AppError::failure("Users.InsertFailed", err.to_string()));
    }

    for role in &user.roles {
        sqlx::query("INSERT INTO users.user_roles (user_id, role_name) VALUES ($1, $2)")
            .bind(user.id)
            .bind(role.as_str())
            .execute(&mut **tx)
            .await
            .map_err(|e| AppError::failure("Users.RoleInsertFailed", e.to_string()))?;
    }
    Ok(())
}

async fn write_user_update(
    tx: &mut sqlx::Transaction<'_, sqlx::Postgres>,
    user: &User,
) -> OrbitResult<()> {
    sqlx::query(
        r#"UPDATE users.users
           SET email = $2, first_name = $3, last_name = $4, password_hash = $5, identity_id = $6, is_active = $7
           WHERE id = $1"#,
    )
    .bind(user.id)
    .bind(&user.email)
    .bind(&user.first_name)
    .bind(&user.last_name)
    .bind(&user.password_hash)
    .bind(&user.identity_id)
    .bind(user.is_active)
    .execute(&mut **tx)
    .await
    .map_err(|e| AppError::failure("Users.UpdateFailed", e.to_string()))?;

    sqlx::query("DELETE FROM users.user_roles WHERE user_id = $1")
        .bind(user.id)
        .execute(&mut **tx)
        .await
        .map_err(|e| AppError::failure("Users.RoleDeleteFailed", e.to_string()))?;

    for role in &user.roles {
        sqlx::query("INSERT INTO users.user_roles (user_id, role_name) VALUES ($1, $2)")
            .bind(user.id)
            .bind(role.as_str())
            .execute(&mut **tx)
            .await
            .map_err(|e| AppError::failure("Users.RoleInsertFailed", e.to_string()))?;
    }
    Ok(())
}

struct PgUsersReadRepository {
    pool: PgPool,
}

#[async_trait]
impl UsersReadRepository for PgUsersReadRepository {
    async fn get_user_by_id(&self, user_id: Uuid) -> OrbitResult<Option<UserResponse>> {
        let rows = sqlx::query(
            r#"SELECT
                u.id,
                u.email,
                u.first_name,
                u.last_name,
                u.is_active,
                u.created_at_utc,
                ur.role_name
            FROM users.users u
            LEFT JOIN users.user_roles ur ON ur.user_id = u.id
            WHERE u.id = $1"#,
        )
        .bind(user_id)
        .fetch_all(&self.pool)
        .await
        .map_err(|e| AppError::failure("Users.QueryError", e.to_string()))?;

        if rows.is_empty() {
            return Ok(None);
        }

        let first = &rows[0];
        let mut roles: Vec<String> = rows
            .iter()
            .filter_map(|r| r.get::<Option<String>, _>("role_name"))
            .filter(|s| !s.trim().is_empty())
            .collect();
        roles.sort();
        roles.dedup();

        Ok(Some(UserResponse {
            id: first.get("id"),
            email: first.get("email"),
            first_name: first.get("first_name"),
            last_name: first.get("last_name"),
            is_active: first.get("is_active"),
            created_at_utc: first.get("created_at_utc"),
            roles,
        }))
    }

    async fn get_all_users(&self) -> OrbitResult<Vec<UserResponse>> {
        let rows = sqlx::query(
            r#"SELECT
                u.id,
                u.email,
                u.first_name,
                u.last_name,
                u.is_active,
                u.created_at_utc,
                ur.role_name
            FROM users.users u
            LEFT JOIN users.user_roles ur ON ur.user_id = u.id
            ORDER BY u.created_at_utc DESC"#,
        )
        .fetch_all(&self.pool)
        .await
        .map_err(|e| AppError::failure("Users.QueryError", e.to_string()))?;

        let mut ordered_ids: Vec<Uuid> = Vec::new();
        let mut map: HashMap<Uuid, UserResponse> = HashMap::new();

        for row in rows {
            let id: Uuid = row.get("id");
            let role_opt: Option<String> = row.get("role_name");
            let entry = map.entry(id).or_insert_with(|| {
                ordered_ids.push(id);
                UserResponse {
                    id,
                    email: row.get("email"),
                    first_name: row.get("first_name"),
                    last_name: row.get("last_name"),
                    is_active: row.get("is_active"),
                    created_at_utc: row.get("created_at_utc"),
                    roles: Vec::new(),
                }
            });
            if let Some(role) = role_opt {
                if !role.trim().is_empty() && !entry.roles.contains(&role) {
                    entry.roles.push(role);
                }
            }
        }

        let mut out = Vec::with_capacity(ordered_ids.len());
        for id in ordered_ids {
            if let Some(mut u) = map.remove(&id) {
                u.roles.sort();
                out.push(u);
            }
        }
        Ok(out)
    }

    async fn get_permissions_by_identity_id(
        &self,
        identity_id: &str,
    ) -> OrbitResult<Option<PermissionsResponse>> {
        let rows = sqlx::query(
            r#"SELECT DISTINCT
                u.id AS user_id,
                rp.permission_code AS permission
            FROM users.users u
            JOIN users.user_roles ur ON ur.user_id = u.id
            JOIN users.role_permissions rp ON rp.role_name = ur.role_name
            WHERE u.identity_id = $1 AND u.is_active = TRUE"#,
        )
        .bind(identity_id)
        .fetch_all(&self.pool)
        .await
        .map_err(|e| AppError::failure("Users.PermissionsQueryError", e.to_string()))?;

        if rows.is_empty() {
            return Ok(None);
        }

        let user_id: Uuid = rows[0].get("user_id");
        let mut permissions: Vec<String> = rows
            .into_iter()
            .map(|r| r.get::<String, _>("permission"))
            .collect();
        permissions.sort();
        permissions.dedup();
        Ok(Some(PermissionsResponse {
            user_id,
            permissions,
        }))
    }
}

struct UsersPermissionService {
    api: Arc<UsersModuleApi>,
}

#[async_trait]
impl PermissionService for UsersPermissionService {
    async fn get_user_permissions(&self, identity_id: &str) -> OrbitResult<PermissionsResponse> {
        self.api.get_user_permissions(identity_id).await
    }

    async fn get_or_provision_external_user(
        &self,
        ext: ExternalIdentityInfo,
    ) -> OrbitResult<PermissionsResponse> {
        self.api
            .provision_external_user(ProvisionExternalUserCommand {
                identity_id: ext.identity_id.clone(),
                email: ext.email,
                first_name: ext.first_name,
                last_name: ext.last_name,
            })
            .await?;
        self.api.get_user_permissions(&ext.identity_id).await
    }
}

struct UsersOutboxDispatcher {
    api: Arc<UsersModuleApi>,
}

#[async_trait]
impl ModuleOutboxDispatcher for UsersOutboxDispatcher {
    fn handlers_for(&self, event_type: &str) -> Vec<&'static str> {
        match event_type {
            UserRegisteredDomainEvent::EVENT_TYPE => vec!["UserRegisteredDomainEventHandler"],
            UserProfileUpdatedDomainEvent::EVENT_TYPE => {
                vec!["UserProfileUpdatedDomainEventHandler"]
            }
            _ => Vec::new(),
        }
    }

    async fn dispatch(
        &self,
        handler_name: &str,
        event_id: Uuid,
        _event_type: &str,
        occurred_on_utc: DateTime<Utc>,
        content: &serde_json::Value,
    ) -> OrbitResult<()> {
        match handler_name {
            "UserRegisteredDomainEventHandler" => {
                let ev: UserRegisteredDomainEvent = serde_json::from_value(content.clone())
                    .map_err(|e| AppError::failure("Outbox.Deserialize", e.to_string()))?;
                self.api
                    .on_user_registered_domain_event(event_id, occurred_on_utc, ev)
                    .await
            }
            "UserProfileUpdatedDomainEventHandler" => {
                let ev: UserProfileUpdatedDomainEvent = serde_json::from_value(content.clone())
                    .map_err(|e| AppError::failure("Outbox.Deserialize", e.to_string()))?;
                self.api
                    .on_user_profile_updated_domain_event(event_id, occurred_on_utc, ev)
                    .await
            }
            _ => Ok(()),
        }
    }
}

pub struct UsersModuleRuntime {
    pub api: Arc<UsersModuleApi>,
    pub permission_service: Arc<dyn PermissionService>,
    pub schema_descriptor: RegisteredModuleSchema,
    pub outbox_handle: JoinHandle<()>,
}

pub fn build_users_module(
    pool: PgPool,
    auth_config: AuthConfig,
    cache: Arc<dyn CacheService>,
    clock: Arc<dyn DateTimeProvider>,
    event_bus: Arc<dyn EventBus>,
    outbox_tracker: Arc<OutboxActivityTracker>,
    span_sink: Option<Arc<dyn SpanSink>>,
) -> UsersModuleRuntime {
    let wakeup = OutboxWakeupSignal::new();
    let is_oidc = auth_config.is_oidc_mode();
    let repo = Arc::new(PgUsersRepository {
        pool: pool.clone(),
        wakeup: wakeup.clone(),
    });
    let read_repo = Arc::new(PgUsersReadRepository { pool: pool.clone() });
    let hasher = Arc::new(Pbkdf2PasswordHasher);
    let jwt_provider = Arc::new(Hs256JwtTokenProvider {
        config: auth_config,
    });

    let api = Arc::new(UsersModuleApi::new(
        repo,
        read_repo,
        hasher,
        jwt_provider,
        cache,
        clock,
        event_bus,
        is_oidc,
    ));

    let permission_service: Arc<dyn PermissionService> = Arc::new(UsersPermissionService {
        api: Arc::clone(&api),
    });

    let dispatcher = Arc::new(UsersOutboxDispatcher {
        api: Arc::clone(&api),
    });
    let outbox_handle = spawn_module_outbox_processor(
        pool,
        MESSAGING_SQL,
        wakeup,
        outbox_tracker,
        dispatcher,
        span_sink,
    );

    UsersModuleRuntime {
        api,
        permission_service,
        schema_descriptor: RegisteredModuleSchema {
            module_name: "Users".into(),
            schema_name: "users".into(),
            db_context: "UsersDbContext".into(),
        },
        outbox_handle,
    }
}
