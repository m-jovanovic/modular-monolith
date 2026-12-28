//! PostgreSQL plumbing: connection strings, the per-module transaction scope, outbox writes and schema checks.

use std::future::Future;
use std::str::FromStr;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};

use serde::Serialize;
use sqlx::postgres::{PgConnectOptions, PgPoolOptions, PgSslMode};
use sqlx::{AssertSqlSafe, PgPool, Postgres, Row, Transaction};
use tokio::sync::{Mutex, Notify, Semaphore};

use crate::domain::{AppError, AppResult, DomainEventEnvelope};
use crate::telemetry::current_trace_parent;

/// `schema.table`, refusing anything that is not a plain lower-case identifier.
pub fn qualified_table(schema: &str, table: &str) -> String {
    let valid = |s: &str| {
        !s.is_empty()
            && s.chars()
                .all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || c == '_')
    };
    assert!(
        valid(schema) && valid(table),
        "invalid identifier {schema}.{table}"
    );
    format!("{schema}.{table}")
}

/// The wire name an outbox row carries: `<EventName>.v1`. Only this form is dispatched.
pub fn outbox_wire_name(event_type: &str) -> String {
    format!("{event_type}.v1")
}

/// Writes an aggregate's domain events to `<schema>.outbox_messages` inside the caller's transaction.
/// Returns whether anything was written, so the caller can wake the outbox processor after commit.
pub async fn insert_outbox_events(
    tx: &mut Transaction<'_, Postgres>,
    schema: &str,
    events: &[DomainEventEnvelope],
) -> AppResult<bool> {
    if events.is_empty() {
        return Ok(false);
    }
    let table = qualified_table(schema, "outbox_messages");
    // Nearly every write raises one event, and a plain insert costs PostgreSQL about half of what the
    // array form below does for a single row.
    if let [event] = events {
        let sql = format!(
            "INSERT INTO {table} (id, type, content, trace_parent, occurred_on_utc) \
             VALUES ($1, $2, $3, $4, $5)"
        );
        sqlx::query(AssertSqlSafe(sql))
            .bind(event.id)
            .bind(outbox_wire_name(&event.event_type))
            .bind(&event.content)
            .bind(current_trace_parent())
            .bind(event.occurred_on_utc)
            .execute(&mut **tx)
            .await
            .map_err(|e| AppError::failure("Outbox.InsertFailed", e.to_string()))?;
        return Ok(true);
    }

    // Several events in one statement: one round trip whatever the number of them.
    let sql = format!(
        "INSERT INTO {table} (id, type, content, trace_parent, occurred_on_utc) \
         SELECT m.id, m.type, m.content, $4::text, m.occurred_on_utc \
         FROM unnest($1::uuid[], $2::text[], $3::jsonb[], $5::timestamptz[]) \
           AS m(id, type, content, occurred_on_utc)"
    );
    sqlx::query(AssertSqlSafe(sql))
        .bind(events.iter().map(|e| e.id).collect::<Vec<_>>())
        .bind(
            events
                .iter()
                .map(|e| outbox_wire_name(&e.event_type))
                .collect::<Vec<_>>(),
        )
        .bind(events.iter().map(|e| &e.content).collect::<Vec<_>>())
        .bind(current_trace_parent())
        .bind(events.iter().map(|e| e.occurred_on_utc).collect::<Vec<_>>())
        .execute(&mut **tx)
        .await
        .map_err(|e| AppError::failure("Outbox.InsertFailed", e.to_string()))?;
    Ok(true)
}

// A quoted Npgsql value may contain semicolons. Two matching quotes escape one.
fn database_settings(mut raw: &str) -> Result<Vec<(String, String)>, String> {
    let mut settings = Vec::new();
    while let Some(i) = raw.find(['=', ';']) {
        let key = raw[..i].trim().to_ascii_lowercase();
        let delimiter = raw.as_bytes()[i];
        raw = raw[i + 1..].trim_start();
        if delimiter == b';' {
            continue;
        }
        let value = if let Some(quote @ ('"' | '\'')) = raw.chars().next() {
            raw = &raw[1..];
            let mut value = String::new();
            loop {
                let (part, rest) = raw
                    .split_once(quote)
                    .ok_or("Unterminated quoted database setting")?;
                value.push_str(part);
                if let Some(tail) = rest.strip_prefix(quote) {
                    raw = tail;
                    value.push(quote);
                } else {
                    raw = rest.trim_start();
                    if !raw.is_empty() && !raw.starts_with(';') {
                        return Err("Unexpected characters after quoted database setting".into());
                    }
                    break;
                }
            }
            value
        } else {
            let (value, rest) = raw.split_once(';').unwrap_or((raw, ""));
            raw = rest;
            value.trim_end().to_owned()
        };
        settings.push((key, value));
    }
    Ok(settings)
}

pub fn parse_pg_connect_options(raw: &str) -> Result<PgConnectOptions, String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Err("Database connection string is empty.".to_string());
    }

    if trimmed.starts_with("postgres://") || trimmed.starts_with("postgresql://") {
        return PgConnectOptions::from_str(trimmed)
            .map_err(|e| format!("Invalid PostgreSQL URL: {e}"));
    }

    // Parse ADO.NET / Npgsql key-value connection string:
    // Host=postgres;Port=5432;Database=modular_monolith;Username=modular_monolith;Password=modular_monolith_dev_password;...
    let mut opts = PgConnectOptions::new();
    let mut found_any = false;

    for (key, value) in database_settings(trimmed)? {
        let val = value.as_str();
        match key.as_str() {
            "host" | "server" | "data source" => {
                opts = opts.host(val);
                found_any = true;
            }
            "port" => {
                let port: u16 = val
                    .parse()
                    .map_err(|e| format!("Invalid Port '{val}' in connection string: {e}"))?;
                opts = opts.port(port);
                found_any = true;
            }
            "database" | "initial catalog" => {
                opts = opts.database(val);
                found_any = true;
            }
            "username" | "user id" | "userid" | "uid" | "user" => {
                opts = opts.username(val);
                found_any = true;
            }
            "password" | "pwd" => {
                opts = opts.password(val);
                found_any = true;
            }
            "ssl mode" | "sslmode" => {
                let mode = match val.to_ascii_lowercase().as_str() {
                    "disable" => PgSslMode::Disable,
                    "allow" => PgSslMode::Allow,
                    "prefer" => PgSslMode::Prefer,
                    "require" => PgSslMode::Require,
                    "verifyca" | "verify-ca" => PgSslMode::VerifyCa,
                    "verifyfull" | "verify-full" => PgSslMode::VerifyFull,
                    _ => return Err(format!("Unknown SSL Mode '{val}' in connection string.")),
                };
                opts = opts.ssl_mode(mode);
            }
            _ => {}
        }
    }

    if !found_any {
        return Err(
            "Connection string is neither a postgres:// URL nor a valid Host=... key-value string."
                .to_string(),
        );
    }

    Ok(opts)
}

pub async fn create_pg_pool(connection_string: &str) -> Result<PgPool, String> {
    // Plans are left to PostgreSQL's default (`plan_cache_mode = auto`): after five runs a prepared
    // statement keeps one cached plan, unless plans made for each call's values are estimated to run
    // cheaper. Planning a point read costs several times its execution, so asking for a fresh plan on
    // every call spends most of the database's CPU on planning. The list queries put only the filters
    // the caller set into their SQL (see `where_clause`), so no statement relies on a per-call plan to
    // drop an unused `$1 IS NULL OR column = $1` filter.
    let options = parse_pg_connect_options(connection_string)?
        // sqlx prepares each distinct statement once per connection and closes the least recently used
        // one beyond this capacity (100 by default). The modules issue more statements than that, and a
        // closed statement costs a parse and an extra round trip the next time it runs.
        .statement_cache_capacity(256);
    PgPoolOptions::new()
        // All six runtimes cap their pool at 64 connections, so they offer PostgreSQL the same concurrency.
        .max_connections(64)
        // Like Npgsql and pgx, hand out pooled connections without a round-trip ping first;
        // a broken connection surfaces as an error on the first query instead.
        .test_before_acquire(false)
        .acquire_timeout(Duration::from_secs(15))
        .connect_with(options)
        .await
        .map_err(|e| format!("Failed to connect to PostgreSQL: {e}"))
}

/// Two searches that read a whole table run at the same time. The scan is parallel, so two of them already use
/// most of a database server's processors, and more would only slow down everything else.
static TABLE_SCANS: Semaphore = Semaphore::const_new(2);

/// Runs a search that reads a whole table once it has a place. `scan` takes its connection after the wait, or
/// waiting searches would empty the pool. A request that goes away leaves the queue, but PostgreSQL finishes a
/// scan that has started, so that one keeps its place until then.
pub async fn run_table_scan<T: Send + 'static>(
    scan: impl Future<Output = T> + Send + 'static,
) -> T {
    let permit = TABLE_SCANS
        .acquire()
        .await
        .expect("the table scan semaphore is never closed");
    let job = tokio::spawn(async move {
        let _permit = permit;
        scan.await
    });
    match job.await {
        Ok(value) => value,
        Err(error) => std::panic::resume_unwind(error.into_panic()),
    }
}

/// `WHERE a AND b` for the filters a list query applies, or nothing when it applies none.
///
/// A filter the caller did not set stays out of the statement. Written as `$1 IS NULL OR column = $1`
/// it would need a plan made for each call's values to use an index; a statement that holds only its
/// real filters gets a plan PostgreSQL can cache. The parameters keep their positions either way:
/// one that no filter mentions is still bound, and ignored.
pub fn where_clause(filters: &[&str]) -> String {
    if filters.is_empty() {
        String::new()
    } else {
        format!("WHERE {}", filters.join(" AND "))
    }
}

pub async fn verify_zero_public_schema_tables(pool: &PgPool) -> Result<(), String> {
    let rows = sqlx::query(
        r#"
        SELECT table_name
        FROM information_schema.tables
        WHERE table_schema = 'public'
          AND table_type = 'BASE TABLE'
        ORDER BY table_name
        "#,
    )
    .fetch_all(pool)
    .await
    .map_err(|e| format!("Failed querying information_schema.tables: {e}"))?;

    if !rows.is_empty() {
        let names: Vec<String> = rows
            .into_iter()
            .map(|r| r.get::<String, _>("table_name"))
            .collect();
        return Err(format!(
            "Schema isolation violation: tables found in 'public' schema: {}",
            names.join(", ")
        ));
    }
    Ok(())
}

pub async fn check_schema_health(pool: &PgPool, schema: &str) -> Result<f64, String> {
    let start = Instant::now();
    let exists: bool = sqlx::query_scalar(
        r#"
        SELECT EXISTS (
            SELECT 1
            FROM information_schema.schemata
            WHERE schema_name = $1
        )
        "#,
    )
    .bind(schema)
    .fetch_one(pool)
    .await
    .map_err(|e| e.to_string())?;

    let elapsed_ms = (start.elapsed().as_secs_f64() * 1000.0 * 100.0).round() / 100.0;
    if exists {
        Ok(elapsed_ms)
    } else {
        Err(format!("Schema '{schema}' does not exist."))
    }
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct RegisteredModuleSchema {
    pub module_name: String,
    pub schema_name: String,
    pub db_context: String,
}

pub struct SharedModuleTx {
    pub schema: &'static str,
    pub tx: Mutex<Option<Transaction<'static, Postgres>>>,
    pub wrote_outbox: AtomicBool,
}

tokio::task_local! {
    static ACTIVE_MODULE_TX: Arc<SharedModuleTx>;
}

pub fn try_active_module_tx(schema: &str) -> Option<Arc<SharedModuleTx>> {
    ACTIVE_MODULE_TX
        .try_with(Arc::clone)
        .ok()
        .filter(|ctx| ctx.schema == schema)
}

pub async fn run_in_module_tx<F, T>(
    pool: &PgPool,
    schema: &'static str,
    wakeup: &OutboxWakeupSignal,
    fut: F,
) -> AppResult<T>
where
    F: Future<Output = AppResult<T>>,
{
    if try_active_module_tx(schema).is_some() {
        return fut.await;
    }

    let tx = pool
        .begin()
        .await
        .map_err(|e| AppError::failure("Database.BeginTx", e.to_string()))?;
    let shared = Arc::new(SharedModuleTx {
        schema,
        tx: Mutex::new(Some(tx)),
        wrote_outbox: AtomicBool::new(false),
    });

    // An error drops the shared transaction, which rolls it back.
    let val = ACTIVE_MODULE_TX.scope(Arc::clone(&shared), fut).await?;
    let tx = shared.tx.lock().await.take();
    if let Some(tx) = tx {
        tx.commit()
            .await
            .map_err(|e| AppError::failure("Database.CommitTx", e.to_string()))?;
    }
    if shared.wrote_outbox.load(Ordering::SeqCst) {
        wakeup.pulse();
    }
    Ok(val)
}

/// Wakes a module's outbox workers after a commit that wrote outbox rows.
///
/// A pulse wakes one waiting worker. With none waiting it is remembered (once), so the next worker
/// that goes idle polls again instead of missing rows committed while every worker was busy.
#[derive(Clone, Default)]
pub struct OutboxWakeupSignal {
    notify: Arc<Notify>,
}

impl OutboxWakeupSignal {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn pulse(&self) {
        self.notify.notify_one();
    }

    pub async fn wait(&self) {
        self.notify.notified().await;
    }

    pub async fn wait_or_timeout(&self, fallback: Duration) {
        let _ = tokio::time::timeout(fallback, self.notify.notified()).await;
    }
}

/// Runs `fut` inside an already-open transaction as the module's active scope, used by inbox consumers
/// that claim the message in the same transaction as the handler's writes.
pub(crate) async fn scope_module_tx<F, T>(shared: Arc<SharedModuleTx>, fut: F) -> T
where
    F: Future<Output = T>,
{
    ACTIVE_MODULE_TX.scope(shared, fut).await
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_both_postgres_url_and_adonet_connection_strings() {
        let url_opts =
            parse_pg_connect_options("postgres://modular_monolith:modular_monolith_dev_password@localhost:5432/modular_monolith")
                .expect("valid postgres URL");
        assert_eq!(url_opts.get_host(), "localhost");
        assert_eq!(url_opts.get_port(), 5432);
        assert_eq!(url_opts.get_username(), "modular_monolith");
        assert_eq!(url_opts.get_database(), Some("modular_monolith"));

        let ado_opts = parse_pg_connect_options(
            "Host=postgres;Port=15431;Database=modular_monolith;Username=modular_monolith;Password=modular_monolith_dev_password;Include Error Detail=true",
        )
        .expect("valid ADO.NET connection string");
        assert_eq!(ado_opts.get_host(), "postgres");
        assert_eq!(ado_opts.get_port(), 15431);
        assert_eq!(ado_opts.get_username(), "modular_monolith");
        assert_eq!(ado_opts.get_database(), Some("modular_monolith"));
    }

    #[test]
    fn quoted_database_settings_preserve_delimiters_and_escaped_quotes() {
        let raw = r#"Host=db;Uid='alice;owner';Pwd=" a;Host=other;""secret"" ";Database=app"#;
        let opts = parse_pg_connect_options(raw).unwrap();
        assert_eq!(opts.get_host(), "db");
        assert_eq!(opts.get_username(), "alice;owner");
        assert_eq!(opts.get_database(), Some("app"));
        assert_eq!(
            database_settings(raw).unwrap()[2].1,
            r#" a;Host=other;"secret" "#
        );
        for malformed in ["Host=db;Pwd='secret", "Host=db;Pwd='secret'junk"] {
            assert!(!parse_pg_connect_options(malformed)
                .unwrap_err()
                .contains("secret"));
        }
    }

    #[test]
    fn connection_strings_reject_invalid_ports_and_honor_ssl_mode() {
        assert!(parse_pg_connect_options("   ").is_err());
        assert!(parse_pg_connect_options("postgres://:bad-port").is_err());
        assert!(parse_pg_connect_options("UnknownKey=abc;NoEquals").is_err());
        assert!(parse_pg_connect_options("Host=localhost;Port=abc").is_err());

        let with_ssl = |ssl: &str| {
            parse_pg_connect_options(&format!(
                "Server=db.local;Initial Catalog=modular_monolith;User Id=u;Pwd=p;SSL Mode={ssl};;Ignored"
            ))
        };
        for (ssl, expected) in [
            ("Disable", PgSslMode::Disable),
            ("allow", PgSslMode::Allow),
            ("prefer", PgSslMode::Prefer),
            ("require", PgSslMode::Require),
            ("Verify-CA", PgSslMode::VerifyCa),
            ("VerifyFull", PgSslMode::VerifyFull),
            ("verify-full", PgSslMode::VerifyFull),
        ] {
            let opts = with_ssl(ssl).expect("valid conn");
            assert_eq!(
                std::mem::discriminant(&opts.get_ssl_mode()),
                std::mem::discriminant(&expected),
                "{ssl}"
            );
        }
        assert!(with_ssl("Verify_Full").unwrap_err().contains("SSL Mode"));
    }

    #[tokio::test]
    async fn identifiers_wire_names_scope_and_wakeup_behave() {
        assert_eq!(
            qualified_table("orders", "outbox_messages"),
            "orders.outbox_messages"
        );
        assert!(std::panic::catch_unwind(|| qualified_table("orders; drop", "x")).is_err());
        assert_eq!(
            outbox_wire_name("OrderPlacedDomainEvent"),
            "OrderPlacedDomainEvent.v1"
        );
        assert!(try_active_module_tx("users").is_none());
        assert_eq!(where_clause(&[]), "");
        assert_eq!(
            where_clause(&["o.customer_id = $1", "o.status = $2"]),
            "WHERE o.customer_id = $1 AND o.status = $2"
        );

        let wakeup = OutboxWakeupSignal::default();
        wakeup.pulse();
        wakeup.pulse();
        let start = Instant::now();
        wakeup.wait_or_timeout(Duration::from_secs(1)).await;
        assert!(start.elapsed() < Duration::from_millis(500));
        let second = Instant::now();
        wakeup.wait_or_timeout(Duration::from_millis(20)).await;
        assert!(
            second.elapsed() >= Duration::from_millis(19),
            "two pulses must coalesce"
        );
    }

    #[tokio::test]
    async fn a_wakeup_pulse_wakes_one_waiting_worker() {
        let wakeup = OutboxWakeupSignal::new();
        let woken = Arc::new(std::sync::atomic::AtomicUsize::new(0));
        let waiters: Vec<_> = (0..3)
            .map(|_| {
                let (wakeup, woken) = (wakeup.clone(), Arc::clone(&woken));
                tokio::spawn(async move {
                    wakeup.wait().await;
                    woken.fetch_add(1, Ordering::SeqCst);
                })
            })
            .collect();
        // On this single-threaded test runtime a yield runs every other task until it waits again.
        tokio::task::yield_now().await;
        assert_eq!(woken.load(Ordering::SeqCst), 0);
        for expected in 1..=3 {
            wakeup.pulse();
            tokio::task::yield_now().await;
            assert_eq!(woken.load(Ordering::SeqCst), expected);
        }
        for waiter in waiters {
            waiter.await.unwrap();
        }
    }
}
