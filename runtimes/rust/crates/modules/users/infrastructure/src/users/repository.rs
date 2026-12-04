use std::sync::atomic::Ordering;

use async_trait::async_trait;
use orbit_common_domain::{AppError, DomainEventEnvelope, OrbitResult};
use orbit_common_infrastructure::{
    insert_outbox_events_in_tx, try_active_module_tx, OutboxWakeupSignal,
};
use orbit_users_application::UsersRepository;
use orbit_users_domain::{Role, User, UserErrors};
use sqlx::{PgPool, Row};
use uuid::Uuid;

use crate::database::MESSAGING_SQL;

pub(crate) struct PgUsersRepository {
    pub(crate) pool: PgPool,
    pub(crate) wakeup: OutboxWakeupSignal,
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
