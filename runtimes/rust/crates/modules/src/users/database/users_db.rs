use std::sync::atomic::Ordering;

use crate::users::domain::{Role, User, UserErrors};
use modular_monolith_common::database::insert_outbox_events;
use modular_monolith_common::database::run_in_module_tx;
use modular_monolith_common::database::try_active_module_tx;
use modular_monolith_common::database::OutboxWakeupSignal;
use modular_monolith_common::domain::AppError;
use modular_monolith_common::domain::AppResult;
use modular_monolith_common::domain::DomainEventEnvelope;
use sqlx::postgres::PgRow;
use sqlx::{PgPool, Row};
use uuid::Uuid;

use crate::users::database::SCHEMA;

const ROLES_SQL: &str =
    "SELECT role_name FROM users.user_roles WHERE user_id = $1 ORDER BY role_name ASC";

/// The users module database: aggregate persistence and outbox writes.
pub struct UsersDb {
    pub(crate) pool: PgPool,
    pub(crate) wakeup: OutboxWakeupSignal,
}

impl UsersDb {
    /// The user a statement finds by its one text parameter.
    async fn find_user(&self, sql: &'static str, key: &str) -> AppResult<Option<User>> {
        let Some(row) = sqlx::query(sql)
            .bind(key)
            .fetch_optional(&self.pool)
            .await
            .map_err(|e| AppError::failure("Users.DbError", e.to_string()))?
        else {
            return Ok(None);
        };
        let role_rows = sqlx::query(ROLES_SQL)
            .bind(row.get::<Uuid, _>("id"))
            .fetch_all(&self.pool)
            .await
            .map_err(|e| AppError::failure("Users.DbError", e.to_string()))?;
        Ok(Some(map_user(&row, &role_rows)))
    }

    /// Runs `fut` inside one users transaction, joining the ambient one when there is one.
    pub async fn in_tx<F, T>(&self, fut: F) -> AppResult<T>
    where
        F: std::future::Future<Output = AppResult<T>>,
    {
        run_in_module_tx(&self.pool, SCHEMA, &self.wakeup, fut).await
    }

    /// The user under a row lock, so two changes of one user run one after the other. Only
    /// meaningful inside [`UsersDb::in_tx`].
    pub async fn get_by_id_for_update(&self, id: Uuid) -> AppResult<Option<User>> {
        let shared = try_active_module_tx("users")
            .ok_or_else(|| AppError::failure("Users.TxClosed", "Active tx missing"))?;
        let mut guard = shared.tx.lock().await;
        let tx = guard
            .as_mut()
            .ok_or_else(|| AppError::failure("Users.TxClosed", "Active tx missing"))?;
        let row_opt = sqlx::query(
            "SELECT id, email, first_name, last_name, password_hash, identity_id, is_active, created_at_utc FROM users.users WHERE id = $1 FOR UPDATE",
        )
        .bind(id)
        .fetch_optional(&mut **tx)
        .await
        .map_err(|e| AppError::failure("Users.DbError", e.to_string()))?;

        let Some(row) = row_opt else {
            return Ok(None);
        };
        let role_rows = sqlx::query(ROLES_SQL)
            .bind(id)
            .fetch_all(&mut **tx)
            .await
            .map_err(|e| AppError::failure("Users.DbError", e.to_string()))?;
        Ok(Some(map_user(&row, &role_rows)))
    }

    pub async fn get_by_identity_id(&self, identity_id: &str) -> AppResult<Option<User>> {
        self.find_user(
            "SELECT id, email, first_name, last_name, password_hash, identity_id, is_active, created_at_utc FROM users.users WHERE identity_id = $1",
            identity_id,
        )
        .await
    }

    pub async fn get_by_email(&self, email: &str) -> AppResult<Option<User>> {
        self.find_user(
            "SELECT id, email, first_name, last_name, password_hash, identity_id, is_active, created_at_utc FROM users.users WHERE email = $1",
            email,
        )
        .await
    }

    pub async fn exists_by_email(&self, email: &str) -> AppResult<bool> {
        sqlx::query_scalar("SELECT EXISTS (SELECT 1 FROM users.users WHERE email = $1)")
            .bind(email)
            .fetch_one(&self.pool)
            .await
            .map_err(|e| AppError::failure("Users.DbError", e.to_string()))
    }

    /// Whether any active user has the `Admin` role.
    pub async fn admin_exists(&self) -> AppResult<bool> {
        sqlx::query_scalar(
            r#"SELECT EXISTS (
                SELECT 1
                FROM users.user_roles r
                JOIN users.users u ON u.id = r.user_id
                WHERE r.role_name = $1 AND u.is_active)"#,
        )
        .bind(Role::Admin.as_str())
        .fetch_one(&self.pool)
        .await
        .map_err(|e| AppError::failure("Users.DbError", e.to_string()))
    }

    /// Locks every active administrator until the transaction ends and tells whether one besides
    /// `user_id` remains. Call it before [`UsersDb::get_by_id_for_update`]: every caller then takes
    /// the row locks in the same order, and two administrators who remove each other are handled
    /// one after the other. Only meaningful inside [`UsersDb::in_tx`].
    pub async fn lock_other_administrators(&self, user_id: Uuid) -> AppResult<bool> {
        let shared = try_active_module_tx("users")
            .ok_or_else(|| AppError::failure("Users.TxClosed", "Active tx missing"))?;
        let mut guard = shared.tx.lock().await;
        let tx = guard
            .as_mut()
            .ok_or_else(|| AppError::failure("Users.TxClosed", "Active tx missing"))?;
        let ids: Vec<Uuid> = sqlx::query_scalar(
            r#"SELECT u.id
               FROM users.users u
               JOIN users.user_roles r ON r.user_id = u.id
               WHERE r.role_name = $1 AND u.is_active
               ORDER BY u.id
               FOR UPDATE"#,
        )
        .bind(Role::Admin.as_str())
        .fetch_all(&mut **tx)
        .await
        .map_err(|e| AppError::failure("Users.DbError", e.to_string()))?;
        Ok(ids.iter().any(|id| *id != user_id))
    }

    pub async fn insert(&self, user: &User, events: &[DomainEventEnvelope]) -> AppResult<()> {
        self.in_tx(async {
            let shared = try_active_module_tx(SCHEMA)
                .ok_or_else(|| AppError::failure("Users.TxClosed", "Active tx missing"))?;
            let mut guard = shared.tx.lock().await;
            let tx = guard
                .as_mut()
                .ok_or_else(|| AppError::failure("Users.TxClosed", "Active tx missing"))?;
            write_user_insert(tx, user).await?;
            if insert_outbox_events(tx, SCHEMA, events).await? {
                shared.wrote_outbox.store(true, Ordering::SeqCst);
            }
            Ok(())
        })
        .await
    }

    /// Writes only whether the user is active. Only meaningful inside [`UsersDb::in_tx`], after
    /// [`UsersDb::get_by_id_for_update`].
    pub async fn update_status(&self, user: &User) -> AppResult<()> {
        let shared = try_active_module_tx("users")
            .ok_or_else(|| AppError::failure("Users.TxClosed", "Active tx missing"))?;
        let mut guard = shared.tx.lock().await;
        let tx = guard
            .as_mut()
            .ok_or_else(|| AppError::failure("Users.TxClosed", "Active tx missing"))?;
        sqlx::query("UPDATE users.users SET is_active = $2 WHERE id = $1")
            .bind(user.id)
            .bind(user.is_active)
            .execute(&mut **tx)
            .await
            .map_err(|e| AppError::failure("Users.UpdateFailed", e.to_string()))?;
        Ok(())
    }

    /// Rewrites only the user's roles, leaving the profile columns alone. Only meaningful inside
    /// [`UsersDb::in_tx`], after [`UsersDb::get_by_id_for_update`].
    pub async fn replace_roles(&self, user: &User) -> AppResult<()> {
        let shared = try_active_module_tx("users")
            .ok_or_else(|| AppError::failure("Users.TxClosed", "Active tx missing"))?;
        let mut guard = shared.tx.lock().await;
        let tx = guard
            .as_mut()
            .ok_or_else(|| AppError::failure("Users.TxClosed", "Active tx missing"))?;
        write_user_roles(tx, user).await
    }

    /// Called under the same row lock as the profile read. Role and credential writes
    /// belong to their own commands.
    pub(crate) async fn update_profile(
        &self,
        user: &User,
        events: &[DomainEventEnvelope],
    ) -> AppResult<()> {
        let shared = try_active_module_tx(SCHEMA)
            .ok_or_else(|| AppError::failure("Users.TxClosed", "Active tx missing"))?;
        let mut guard = shared.tx.lock().await;
        let tx = guard
            .as_mut()
            .ok_or_else(|| AppError::failure("Users.TxClosed", "Active tx missing"))?;
        sqlx::query("UPDATE users.users SET first_name = $2, last_name = $3 WHERE id = $1")
            .bind(user.id)
            .bind(&user.first_name)
            .bind(&user.last_name)
            .execute(&mut **tx)
            .await
            .map_err(|e| AppError::failure("Users.UpdateFailed", e.to_string()))?;
        if insert_outbox_events(tx, SCHEMA, events).await? {
            shared.wrote_outbox.store(true, Ordering::SeqCst);
        }
        Ok(())
    }
}

fn map_user(row: &PgRow, role_rows: &[PgRow]) -> User {
    User {
        id: row.get("id"),
        email: row.get("email"),
        first_name: row.get("first_name"),
        last_name: row.get("last_name"),
        password_hash: row.get("password_hash"),
        identity_id: row.get("identity_id"),
        is_active: row.get("is_active"),
        created_at_utc: row.get("created_at_utc"),
        roles: role_rows
            .iter()
            .filter_map(|r| Role::from_name(r.get("role_name")))
            .collect(),
        domain_events: Vec::new(),
    }
}

async fn write_user_insert(
    tx: &mut sqlx::Transaction<'_, sqlx::Postgres>,
    user: &User,
) -> AppResult<()> {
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
                return Err(UserErrors::email_already_in_use());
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

async fn write_user_roles(
    tx: &mut sqlx::Transaction<'_, sqlx::Postgres>,
    user: &User,
) -> AppResult<()> {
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
