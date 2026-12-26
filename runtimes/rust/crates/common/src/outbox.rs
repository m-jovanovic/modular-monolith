//! Dispatches a module's `<schema>.outbox_messages` rows to its domain event handlers.
//!
//! Batches are claimed with `FOR UPDATE SKIP LOCKED`, so several workers (and several instances) can
//! poll the same schema without running a handler twice. A failed row is retried after
//! `retry_delay_seconds` until it reaches `max_attempts`; then it stays parked with its last error
//! until an operator retries it ([`retry_failed`]).
//! Only `<EventName>.v1` rows are dispatched; anything else is a failure. Processed outbox rows and
//! inbox records older than `retention_days` are deleted in batches about once an hour, so the tables
//! stay bounded.

use std::collections::{HashMap, HashSet};
use std::future::Future;
use std::pin::Pin;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex, MutexGuard, PoisonError};
use std::time::Duration;

use chrono::{DateTime, Utc};
use futures_util::stream::{self, StreamExt};
use futures_util::FutureExt;
use serde::de::DeserializeOwned;
use serde::Serialize;
use sqlx::{AssertSqlSafe, PgExecutor, PgPool, Postgres, Row, Transaction};
use tokio::task::JoinHandle;
use uuid::Uuid;

use crate::database::{outbox_wire_name, qualified_table, OutboxWakeupSignal};
use crate::domain::{iso_utc, iso_utc_opt, AppError, AppResult};
use crate::telemetry::{
    unix_time_nanos, with_trace_parent, RecordedSpan, SpanKind, SpanSink, W3cTraceContext,
};

pub const BATCH_SIZE: i64 = 25;
const FALLBACK_POLL: Duration = Duration::from_secs(2);
const MIN_RETRY_DELAY_SECONDS: f64 = 1.0;

/// A worker waits this long for a message, and then leaves it to finish on its own, so one slow subscriber
/// does not hold up the module's other events. While any message is left, something is slow and the wait is
/// short.
const PATIENCE: Duration = Duration::from_secs(1);
const SHORT_PATIENCE: Duration = Duration::from_millis(25);
/// Bounds the messages that finish on their own, per module. At the limit the workers wait again.
const MAX_LEFT: usize = 1000;
/// No other process claims a left message during its lease, which is renewed until the message is finished. If the
/// process dies, the message is dispatched again when the lease ends. A normal stop gives the leases back.
const LEASE_SECONDS: f64 = 5.0;
const LEASE_INTERVAL: Duration = Duration::from_secs(1);
const RELEASE_TIMEOUT: Duration = Duration::from_secs(2);

#[derive(Debug, Clone, Copy)]
pub struct OutboxOptions {
    pub max_attempts: i32,
    /// The longest wait between two attempts, see [`next_attempt`].
    pub retry_delay_seconds: i64,
    /// Processed outbox rows and inbox records older than this are deleted; zero or less keeps them.
    pub retention_days: i32,
    /// Competing workers per module in this process, after the host applied [`effective_workers`].
    pub workers: usize,
    /// Messages of its batch one worker has in flight. It follows `EventBus__ConsumerConcurrency`, the
    /// number of them one subscription handles at the same time.
    pub dispatch_concurrency: usize,
}

impl Default for OutboxOptions {
    fn default() -> Self {
        Self {
            max_attempts: 10,
            retry_delay_seconds: 30,
            retention_days: 7,
            workers: 4,
            dispatch_concurrency: 1,
        }
    }
}

/// The number of outbox workers a module may run: `configured`, capped by the connection pool.
///
/// A worker keeps its connection for the whole batch while the handlers it waits for need
/// connections of their own, so the batches of all modules together may hold at most half the pool.
pub fn effective_workers(
    configured: usize,
    pool_max_connections: u32,
    module_count: usize,
) -> usize {
    let pool_share = pool_max_connections as usize / (2 * module_count.max(1));
    configured.clamp(1, pool_share.max(1))
}

const RETENTION_BATCH_SIZE: i64 = 1000;
const RETENTION_INTERVAL: Duration = Duration::from_secs(60 * 60);

/// Deletes one batch of expired processed messages and their consumer rows, returning the count.
fn purge_sql(messages: &str, consumers: &str, foreign_key: &str) -> String {
    format!(
        "WITH expired AS (
            DELETE FROM {messages}
            WHERE id IN (
                SELECT id FROM {messages}
                WHERE processed_on_utc < now() - make_interval(days => $1)
                ORDER BY processed_on_utc
                LIMIT {RETENTION_BATCH_SIZE})
            RETURNING id
        ), consumers AS (
            DELETE FROM {consumers} WHERE {foreign_key} IN (SELECT id FROM expired)
        )
        SELECT COUNT(*)::bigint FROM expired"
    )
}

type HandlerFuture = Pin<Box<dyn Future<Output = AppResult<()>> + Send>>;
type DomainEventHandler =
    Arc<dyn Fn(Uuid, DateTime<Utc>, serde_json::Value) -> HandlerFuture + Send + Sync>;

/// Which handlers run for which domain event, keyed by the `<EventName>.v1` wire name.
#[derive(Default)]
pub struct OutboxRoutes {
    routes: HashMap<String, Vec<(&'static str, DomainEventHandler)>>,
}

impl OutboxRoutes {
    /// Runs `handler` (recorded as `handler_name`) for every `event_type` row.
    pub fn on<E, F, Fut>(&mut self, event_type: &str, handler_name: &'static str, handler: F)
    where
        E: DeserializeOwned + Send + 'static,
        F: Fn(Uuid, DateTime<Utc>, E) -> Fut + Send + Sync + 'static,
        Fut: Future<Output = AppResult<()>> + Send + 'static,
    {
        let handler = Arc::new(handler);
        let erased: DomainEventHandler = Arc::new(move |id, occurred_on_utc, content| {
            let handler = Arc::clone(&handler);
            Box::pin(async move {
                let event: E = serde_json::from_value(content)
                    .map_err(|e| AppError::failure("Outbox.Deserialize", e.to_string()))?;
                handler(id, occurred_on_utc, event).await
            })
        });
        self.routes
            .entry(outbox_wire_name(event_type))
            .or_default()
            .push((handler_name, erased));
    }
}

const MAX_FAILED_LISTED: usize = 100;

/// An unprocessed outbox message whose last dispatch failed.
#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct FailedOutboxMessage {
    pub id: Uuid,
    pub module: &'static str,
    #[serde(rename = "type")]
    pub event_type: String,
    #[serde(with = "iso_utc")]
    pub occurred_on_utc: DateTime<Utc>,
    pub attempts: i32,
    /// Every attempt is used up: the message stays until someone retries it.
    pub is_parked: bool,
    #[serde(with = "iso_utc_opt")]
    pub next_attempt_on_utc: Option<DateTime<Utc>>,
    pub error: String,
}

/// The failed messages of every module, parked ones first, then newest first.
pub async fn list_failed(outboxes: &[Arc<OutboxProcessor>]) -> AppResult<Vec<FailedOutboxMessage>> {
    let mut all = Vec::new();
    for outbox in outboxes {
        all.extend(outbox.failed_messages().await?);
    }
    all.sort_by_key(|m| std::cmp::Reverse((m.is_parked, m.occurred_on_utc, m.id)));
    all.truncate(MAX_FAILED_LISTED);
    Ok(all)
}

/// Makes a failed message of the named module due now and wakes its outbox. Returns `false` when the
/// module is unknown or the message is not a failed, unprocessed one.
pub async fn retry_failed(
    outboxes: &[Arc<OutboxProcessor>],
    module: &str,
    id: Uuid,
) -> AppResult<bool> {
    match outboxes
        .iter()
        .find(|o| o.module_name().eq_ignore_ascii_case(module))
    {
        Some(outbox) => outbox.retry_message(id).await,
        None => Ok(false),
    }
}

/// The attempt count of a message that failed again, and how many seconds it waits for the next attempt.
///
/// A young message waits a quarter of its age, so it is handled soon after a short outage. The quick
/// retries count only once per `retry_delay_seconds` of its age, so it is parked as late as if every wait
/// were a full `retry_delay_seconds`.
fn next_attempt(attempts: i32, age_seconds: f64, retry_delay_seconds: i64) -> (i32, f64) {
    let delay = (age_seconds / 4.0).max(MIN_RETRY_DELAY_SECONDS);
    if delay < retry_delay_seconds as f64 {
        let full_delays = (age_seconds / retry_delay_seconds as f64) as i32;
        (attempts.max(1).max(1 + full_delays), delay)
    } else {
        (attempts + 1, retry_delay_seconds as f64)
    }
}

/// A claimed `outbox_messages` row.
struct ClaimedMessage {
    id: Uuid,
    event_type: String,
    content: serde_json::Value,
    trace_parent: Option<String>,
    occurred_on_utc: DateTime<Utc>,
    attempt_count: i32,
}

/// What one dispatched message writes back: the handlers that ran, and the error when one failed.
struct DispatchOutcome {
    message: ClaimedMessage,
    handlers_that_ran: Vec<&'static str>,
    result: Result<(), String>,
}

enum Dispatched {
    Finished(DispatchOutcome),
    /// Still being handled: the message writes its own outcome later.
    Left(Uuid),
}

pub struct OutboxProcessor {
    pool: PgPool,
    context_name: &'static str,
    messages_table: String,
    consumers_table: String,
    // Built once from the module's compile-time schema name, so they carry no runtime input.
    purge_queries: [Arc<str>; 2],
    routes: OutboxRoutes,
    wakeup: OutboxWakeupSignal,
    options: OutboxOptions,
    span_sink: Option<SpanSink>,
    busy: AtomicUsize,
    /// The messages that finish on their own.
    left: Mutex<HashSet<Uuid>>,
    stopping: AtomicBool,
}

impl OutboxProcessor {
    pub fn new(
        pool: PgPool,
        schema: &'static str,
        context_name: &'static str,
        routes: OutboxRoutes,
        wakeup: OutboxWakeupSignal,
        options: OutboxOptions,
        span_sink: Option<SpanSink>,
    ) -> Self {
        Self {
            pool,
            context_name,
            messages_table: qualified_table(schema, "outbox_messages"),
            consumers_table: qualified_table(schema, "outbox_message_consumers"),
            purge_queries: [
                purge_sql(
                    &qualified_table(schema, "outbox_messages"),
                    &qualified_table(schema, "outbox_message_consumers"),
                    "outbox_message_id",
                )
                .into(),
                purge_sql(
                    &qualified_table(schema, "inbox_messages"),
                    &qualified_table(schema, "inbox_message_consumers"),
                    "inbox_message_id",
                )
                .into(),
            ],
            routes,
            wakeup,
            options: OutboxOptions {
                max_attempts: options.max_attempts.max(1),
                retry_delay_seconds: options.retry_delay_seconds.max(0),
                retention_days: options.retention_days,
                workers: options.workers.max(1),
                dispatch_concurrency: options.dispatch_concurrency.max(1),
            },
            span_sink,
            busy: AtomicUsize::new(0),
            left: Mutex::default(),
            stopping: AtomicBool::new(false),
        }
    }

    /// `OrdersDbContext` -> `Orders`.
    fn module_name(&self) -> &'static str {
        self.context_name
            .strip_suffix("DbContext")
            .unwrap_or(self.context_name)
    }

    pub fn is_busy(&self) -> bool {
        self.busy.load(Ordering::SeqCst) > 0 || !self.left().is_empty()
    }

    fn left(&self) -> MutexGuard<'_, HashSet<Uuid>> {
        self.left.lock().unwrap_or_else(PoisonError::into_inner)
    }

    /// Starts the module's workers. The first one also renews the leases. A commit that wrote outbox rows wakes one idle worker, and a
    /// worker that claims a full batch wakes one more, so the busy workers follow the backlog. Only
    /// the first worker also polls every 2 s as a fallback and purges expired rows; the others wait
    /// for a wake-up, so idle workers add no database load.
    pub fn spawn(self: &Arc<Self>) -> Vec<JoinHandle<()>> {
        (0..self.options.workers)
            .map(|index| {
                let processor = Arc::clone(self);
                tokio::spawn(async move {
                    if index == 0 {
                        tokio::join!(processor.run(true), processor.renew_leases());
                    } else {
                        processor.run(false).await;
                    }
                })
            })
            .collect()
    }

    /// Gives back the leases once the tasks of `spawn` have ended, so another process can dispatch the messages
    /// that are still being handled at once.
    pub async fn stop(&self) {
        self.stopping.store(true, Ordering::SeqCst);
        let left: Vec<Uuid> = self.left().iter().copied().collect();
        if left.is_empty() {
            return;
        }
        let released =
            tokio::time::timeout(RELEASE_TIMEOUT, self.lease(&self.pool, &left, 0.0)).await;
        if let Err(error) = released.unwrap_or_else(|_| Err("timed out".to_string())) {
            tracing::warn!(context = self.context_name, %error, "Giving back the leases of slow outbox messages failed");
        }
    }

    /// Keeps other processes from claiming the messages that finish on their own, with one statement for all of
    /// them.
    async fn renew_leases(&self) {
        loop {
            tokio::time::sleep(LEASE_INTERVAL).await;
            let left: Vec<Uuid> = self.left().iter().copied().collect();
            if left.is_empty() {
                continue;
            }
            if let Err(error) = self.lease(&self.pool, &left, LEASE_SECONDS).await {
                tracing::warn!(context = self.context_name, %error, "Renewing the leases of slow outbox messages failed");
            }
        }
    }

    async fn run(self: &Arc<Self>, polls_on_timer: bool) {
        let mut next_purge = tokio::time::Instant::now();
        loop {
            if let Err(error) = self.process_pending().await {
                tracing::warn!(context = self.context_name, %error, "Outbox cycle failed; will retry");
            }
            if !polls_on_timer {
                self.wakeup.wait().await;
                continue;
            }
            if tokio::time::Instant::now() >= next_purge {
                next_purge = tokio::time::Instant::now() + RETENTION_INTERVAL;
                match self.purge_expired().await {
                    Ok(0) => {}
                    Ok(purged) => {
                        tracing::info!(
                            context = self.context_name,
                            purged,
                            "Purged expired outbox and inbox messages"
                        );
                    }
                    Err(error) => {
                        tracing::warn!(context = self.context_name, %error, "Purging expired messages failed");
                    }
                }
            }
            self.wakeup.wait_or_timeout(FALLBACK_POLL).await;
        }
    }

    /// Deletes processed outbox messages and inbox records older than `retention_days`, in batches.
    pub async fn purge_expired(&self) -> Result<i64, String> {
        if self.options.retention_days <= 0 {
            return Ok(0);
        }
        let mut purged = 0;
        for sql in &self.purge_queries {
            loop {
                let deleted: i64 = sqlx::query_scalar(AssertSqlSafe(Arc::clone(sql)))
                    .bind(self.options.retention_days)
                    .fetch_one(&self.pool)
                    .await
                    .map_err(|e| e.to_string())?;
                purged += deleted;
                if deleted < RETENTION_BATCH_SIZE {
                    break;
                }
            }
        }
        Ok(purged)
    }

    /// Dispatches batches until no message is due.
    pub async fn process_pending(self: &Arc<Self>) -> Result<(), String> {
        while self.process_batch().await? == BATCH_SIZE as usize {}
        Ok(())
    }

    /// Claims and dispatches one batch; returns how many rows it claimed.
    pub async fn process_batch(self: &Arc<Self>) -> Result<usize, String> {
        self.busy.fetch_add(1, Ordering::SeqCst);
        let result = self.claim_and_dispatch().await;
        self.busy.fetch_sub(1, Ordering::SeqCst);
        result
    }

    async fn claim_and_dispatch(self: &Arc<Self>) -> Result<usize, String> {
        let mut tx = self.pool.begin().await.map_err(|e| e.to_string())?;
        let rows = sqlx::query(AssertSqlSafe(format!(
            "SELECT id, type, content, trace_parent, occurred_on_utc, attempt_count FROM {} \
             WHERE processed_on_utc IS NULL AND attempt_count < $1 \
             AND (next_attempt_on_utc IS NULL OR next_attempt_on_utc <= now()) \
             ORDER BY occurred_on_utc LIMIT $2 FOR UPDATE SKIP LOCKED",
            self.messages_table
        )))
        .bind(self.options.max_attempts)
        .bind(BATCH_SIZE)
        .fetch_all(&mut *tx)
        .await
        .map_err(|e| e.to_string())?;
        let messages: Vec<ClaimedMessage> = rows
            .iter()
            .map(|row| ClaimedMessage {
                id: row.get("id"),
                event_type: row.get("type"),
                content: row.get("content"),
                trace_parent: row.get("trace_parent"),
                occurred_on_utc: row.get("occurred_on_utc"),
                attempt_count: row.get("attempt_count"),
            })
            .collect();
        // A full batch means more rows are probably due, so one more worker starts claiming while
        // this one dispatches.
        if rows.len() == BATCH_SIZE as usize && self.options.workers > 1 {
            self.wakeup.pulse();
        }

        let claimed = messages.len();
        let mut handled_before = self.handled_before(&mut tx, &messages).await?;
        // The messages start in claim order with at most `dispatch_concurrency` of them in flight, so 1
        // finishes each message before it starts the next.
        let dispatches: Vec<_> = messages
            .into_iter()
            .map(|message| {
                let handled_before = handled_before.remove(&message.id).unwrap_or_default();
                self.dispatch_or_leave(message, handled_before)
            })
            .collect();
        let dispatched: Vec<Dispatched> = stream::iter(dispatches)
            .buffer_unordered(self.options.dispatch_concurrency)
            .collect()
            .await;
        let mut outcomes = Vec::with_capacity(claimed);
        let mut left = Vec::new();
        for message in dispatched {
            match message {
                Dispatched::Finished(outcome) => outcomes.push(outcome),
                Dispatched::Left(id) => left.push(id),
            }
        }
        self.complete_batch(&mut tx, outcomes).await?;
        if !left.is_empty() {
            self.lease(&mut *tx, &left, LEASE_SECONDS).await?;
        }
        tx.commit().await.map_err(|e| e.to_string())?;
        Ok(claimed)
    }

    /// Dispatches one message and waits for it, but not longer than its patience. A message that takes longer
    /// keeps running and writes its own outcome. With a `dispatch_concurrency` of 1 the messages are handled in
    /// order, so the next one always waits.
    async fn dispatch_or_leave(
        self: &Arc<Self>,
        message: ClaimedMessage,
        handled_before: Vec<String>,
    ) -> Dispatched {
        let id = message.id;
        if self.left().contains(&id) {
            // Its lease ended because it could not be renewed, but this process still handles it.
            return Dispatched::Left(id);
        }
        let event_type = message.event_type.clone();
        let mut dispatch = Box::pin(Arc::clone(self).dispatch(message, handled_before));
        if self.options.dispatch_concurrency == 1 {
            return Dispatched::Finished(dispatch.await);
        }
        let patience = if self.left().is_empty() {
            PATIENCE
        } else {
            SHORT_PATIENCE
        };
        if let Ok(outcome) = tokio::time::timeout(patience, &mut dispatch).await {
            return Dispatched::Finished(outcome);
        }
        if !self.leave(id, &event_type) {
            return Dispatched::Finished(dispatch.await);
        }
        let processor = Arc::clone(self);
        tokio::spawn(async move {
            // A panic also comes back here, so the message is dispatched again when its lease ends.
            let dispatch = std::panic::AssertUnwindSafe(dispatch).catch_unwind();
            processor.finish_left(id, dispatch).await;
            processor.left().remove(&id);
        });
        Dispatched::Left(id)
    }

    /// Returns `false` when there is no room for one more message that finishes on its own.
    fn leave(&self, id: Uuid, event_type: &str) -> bool {
        let mut left = self.left();
        if left.len() >= MAX_LEFT {
            return false;
        }
        left.insert(id);
        if left.len() == 1 {
            tracing::warn!(
                context = self.context_name,
                %id,
                event_type,
                "Outbox message is slow; the outbox continues without waiting for it"
            );
        }
        true
    }

    /// Waits for a message that no batch waits for and writes its outcome. If the write fails, the message is
    /// dispatched again when its lease ends.
    async fn finish_left(
        &self,
        id: Uuid,
        dispatch: impl Future<Output = std::thread::Result<DispatchOutcome>>,
    ) {
        let written = match dispatch.await {
            // It failed because the process stops, and `stop` has made it due.
            Ok(outcome) if outcome.result.is_err() && self.stopping.load(Ordering::SeqCst) => {
                return
            }
            Ok(outcome) => self.complete_left(outcome).await,
            Err(_) => Err("the handler panicked".to_string()),
        };
        if let Err(error) = written {
            tracing::error!(context = self.context_name, %id, %error, "Writing the outcome of a slow outbox message failed");
        }
    }

    async fn complete_left(&self, outcome: DispatchOutcome) -> Result<(), String> {
        let mut tx = self.pool.begin().await.map_err(|e| e.to_string())?;
        // The batch that claimed the message may still hold its row. The update waits for that commit.
        self.complete_batch(&mut tx, vec![outcome]).await?;
        tx.commit().await.map_err(|e| e.to_string())
    }

    /// Skips a message that a batch or its own outcome is writing at this moment: both set what comes next.
    async fn lease(
        &self,
        db: impl PgExecutor<'_>,
        ids: &[Uuid],
        seconds: f64,
    ) -> Result<(), String> {
        sqlx::query(AssertSqlSafe(format!(
            "UPDATE {0} SET next_attempt_on_utc = clock_timestamp() + make_interval(secs => $2) \
             WHERE id IN (SELECT id FROM {0} WHERE id = ANY($1) AND processed_on_utc IS NULL \
             FOR UPDATE SKIP LOCKED)",
            self.messages_table
        )))
        .bind(ids)
        .bind(seconds)
        .execute(db)
        .await
        .map(|_| ())
        .map_err(|e| e.to_string())
    }

    /// The handlers an earlier attempt already ran, per message. Only a retried message can have any:
    /// each handler is recorded once it succeeds.
    async fn handled_before(
        &self,
        tx: &mut Transaction<'_, Postgres>,
        messages: &[ClaimedMessage],
    ) -> Result<HashMap<Uuid, Vec<String>>, String> {
        let retried: Vec<Uuid> = messages
            .iter()
            .filter(|message| message.attempt_count > 0)
            .map(|message| message.id)
            .collect();
        let mut handled: HashMap<Uuid, Vec<String>> = HashMap::new();
        if retried.is_empty() {
            return Ok(handled);
        }
        let rows: Vec<(Uuid, String)> = sqlx::query_as(AssertSqlSafe(format!(
            "SELECT outbox_message_id, name FROM {} WHERE outbox_message_id = ANY($1)",
            self.consumers_table
        )))
        .bind(&retried)
        .fetch_all(&mut **tx)
        .await
        .map_err(|e| e.to_string())?;
        for (id, name) in rows {
            handled.entry(id).or_default().push(name);
        }
        Ok(handled)
    }

    /// The batch commits or rolls back as one transaction, so what its messages have to write back (the
    /// handlers that ran, the messages that are done) is written once at the end instead of after every
    /// message.
    async fn complete_batch(
        &self,
        tx: &mut Transaction<'_, Postgres>,
        outcomes: Vec<DispatchOutcome>,
    ) -> Result<(), String> {
        let mut processed: Vec<Uuid> = Vec::with_capacity(outcomes.len());
        // Parallel arrays: one `outbox_message_consumers` row each.
        let mut handled_ids: Vec<Uuid> = Vec::with_capacity(outcomes.len());
        let mut handler_names: Vec<&'static str> = Vec::with_capacity(outcomes.len());
        for outcome in outcomes {
            let message = outcome.message;
            for name in outcome.handlers_that_ran {
                handled_ids.push(message.id);
                handler_names.push(name);
            }
            let Err(error) = outcome.result else {
                processed.push(message.id);
                continue;
            };
            crate::metrics::metrics().add(
                crate::metrics::OUTBOX_FAILED,
                1,
                &[("context", self.context_name)],
            );
            let age = (Utc::now() - message.occurred_on_utc).as_seconds_f64();
            let (attempts, retry_in_seconds) =
                next_attempt(message.attempt_count, age, self.options.retry_delay_seconds);
            if attempts >= self.options.max_attempts {
                crate::metrics::metrics().add(
                    crate::metrics::OUTBOX_PARKED,
                    1,
                    &[("context", self.context_name)],
                );
            }
            let error: String = error.chars().take(1900).collect();
            self.log_failure(
                message.id,
                &message.event_type,
                attempts,
                retry_in_seconds,
                &error,
            );
            sqlx::query(AssertSqlSafe(format!(
                "UPDATE {} SET attempt_count = $2, error = $3, \
                 next_attempt_on_utc = clock_timestamp() + make_interval(secs => $4) WHERE id = $1",
                self.messages_table
            )))
            .bind(message.id)
            .bind(attempts)
            .bind(&error)
            .bind(retry_in_seconds)
            .execute(&mut **tx)
            .await
            .map_err(|e| e.to_string())?;
        }
        if !processed.is_empty() {
            crate::metrics::metrics().add(
                crate::metrics::OUTBOX_DISPATCHED,
                processed.len() as i64,
                &[("context", self.context_name)],
            );
        }
        if !processed.is_empty() || !handled_ids.is_empty() {
            sqlx::query(AssertSqlSafe(format!(
                "WITH handled AS ( \
                   INSERT INTO {} (outbox_message_id, name) SELECT * FROM unnest($1::uuid[], $2::text[]) \
                   ON CONFLICT (outbox_message_id, name) DO NOTHING) \
                 UPDATE {} SET processed_on_utc = now(), error = NULL, next_attempt_on_utc = NULL \
                 WHERE id = ANY($3)",
                self.consumers_table, self.messages_table
            )))
            .bind(&handled_ids)
            .bind(&handler_names)
            .bind(&processed)
            .execute(&mut **tx)
            .await
            .map_err(|e| e.to_string())?;
        }
        Ok(())
    }

    async fn failed_messages(&self) -> AppResult<Vec<FailedOutboxMessage>> {
        let rows = sqlx::query(AssertSqlSafe(format!(
            "SELECT id, type, occurred_on_utc, attempt_count, next_attempt_on_utc, \
             COALESCE(error, '') AS error FROM {} \
             WHERE processed_on_utc IS NULL AND attempt_count > 0 \
             ORDER BY (attempt_count >= $1) DESC, occurred_on_utc DESC, id DESC LIMIT $2",
            self.messages_table
        )))
        .bind(self.options.max_attempts)
        .bind(MAX_FAILED_LISTED as i64)
        .fetch_all(&self.pool)
        .await
        .map_err(|e| AppError::failure("Outbox.ListFailed", e.to_string()))?;
        Ok(rows
            .iter()
            .map(|row| {
                let attempts: i32 = row.get("attempt_count");
                let is_parked = attempts >= self.options.max_attempts;
                let next_attempt_on_utc: Option<DateTime<Utc>> = row.get("next_attempt_on_utc");
                FailedOutboxMessage {
                    id: row.get("id"),
                    module: self.module_name(),
                    event_type: row.get("type"),
                    occurred_on_utc: row.get("occurred_on_utc"),
                    attempts,
                    is_parked,
                    next_attempt_on_utc: next_attempt_on_utc.filter(|_| !is_parked),
                    error: row.get("error"),
                }
            })
            .collect())
    }

    async fn retry_message(&self, id: Uuid) -> AppResult<bool> {
        // The attempt count stays above zero, so the handlers that already ran are still skipped.
        let updated = sqlx::query(AssertSqlSafe(format!(
            "UPDATE {} SET attempt_count = LEAST(1, $2 - 1), next_attempt_on_utc = NULL \
             WHERE id = $1 AND processed_on_utc IS NULL AND attempt_count > 0",
            self.messages_table
        )))
        .bind(id)
        .bind(self.options.max_attempts)
        .execute(&self.pool)
        .await
        .map_err(|e| AppError::failure("Outbox.Retry", e.to_string()))?
        .rows_affected();
        if updated > 0 {
            self.wakeup.pulse();
        }
        Ok(updated > 0)
    }

    async fn dispatch(
        self: Arc<Self>,
        message: ClaimedMessage,
        handled_before: Vec<String>,
    ) -> DispatchOutcome {
        let parent = W3cTraceContext::from_parent(message.trace_parent.as_deref());
        let (ctx, parent_span_id) = parent.child_span();
        let traceparent = ctx.to_traceparent();
        let start_ns = unix_time_nanos();

        let mut handlers_that_ran = Vec::new();
        let result: Result<(), String> = async {
            let handlers = self.routes.routes.get(&message.event_type).ok_or_else(|| {
                format!("Unsupported outbox event type '{}'.", message.event_type)
            })?;
            for (handler_name, handler) in handlers {
                if handled_before.iter().any(|name| name == handler_name) {
                    continue;
                }
                with_trace_parent(
                    Some(traceparent.clone()),
                    handler(message.id, message.occurred_on_utc, message.content.clone()),
                )
                .await
                .map_err(|e| e.to_string())?;
                handlers_that_ran.push(*handler_name);
            }
            Ok(())
        }
        .await;

        if let Some(sink) = &self.span_sink {
            sink.record_span(RecordedSpan {
                trace_id: ctx.trace_id,
                span_id: ctx.span_id,
                parent_span_id: Some(parent_span_id),
                name: format!("outbox.dispatch {}", self.context_name),
                kind: SpanKind::Producer,
                start_time_unix_nano: start_ns,
                end_time_unix_nano: unix_time_nanos(),
                status_error: result.as_ref().err().cloned(),
                attributes: vec![
                    ("messaging.outbox.context".into(), self.context_name.into()),
                    ("messaging.message.id".into(), message.id.to_string()),
                    (
                        "messaging.domain_event.type".into(),
                        message.event_type.clone(),
                    ),
                ],
            });
        }
        DispatchOutcome {
            message,
            handlers_that_ran,
            result,
        }
    }

    fn log_failure(
        &self,
        id: Uuid,
        event_type: &str,
        attempt: i32,
        retry_in_seconds: f64,
        error: &str,
    ) {
        if attempt >= self.options.max_attempts {
            tracing::error!(
                context = self.context_name,
                %id,
                event_type,
                attempt,
                error,
                "Outbox message exhausted its attempts and stays parked"
            );
        } else {
            tracing::warn!(
                context = self.context_name,
                %id,
                event_type,
                attempt,
                retry_in_seconds,
                error,
                "Outbox message failed; retrying"
            );
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn malformed_payload_fails_before_the_handler_and_traces_the_original_message() {
        let mut routes = OutboxRoutes::default();
        routes.on("Submitted", "Notify", async |_, _, _: u32| {
            panic!("invalid payload reached the handler")
        });
        let sink = SpanSink::in_memory();
        let processor = test_processor(routes, 1, Some(sink.clone()));
        let parent = W3cTraceContext::generate_root();
        let message = ClaimedMessage {
            id: Uuid::new_v4(),
            event_type: "Submitted.v1".into(),
            content: serde_json::json!("not a number"),
            trace_parent: Some(parent.to_traceparent()),
            occurred_on_utc: Utc::now(),
            attempt_count: 0,
        };

        let outcome = processor.dispatch(message, Vec::new()).await;
        let error = outcome.result.unwrap_err();
        assert!(error.starts_with("Outbox.Deserialize: "));
        assert!(outcome.handlers_that_ran.is_empty());
        let spans = sink.recorded();
        let span = &spans[0];
        assert_eq!(span.trace_id, parent.trace_id);
        assert_eq!(span.parent_span_id, Some(parent.span_id));
        assert_eq!(span.status_error, Some(error));
    }

    #[test]
    fn effective_workers_are_capped_by_half_the_pool_shared_between_the_modules() {
        // (configured, pool max connections, modules) -> workers per module
        let cases = [
            ((4, 64, 5), 4),
            ((8, 64, 5), 6),
            ((1, 64, 5), 1),
            ((4, 39, 5), 3),
            ((4, 10, 5), 1),
            ((4, 0, 5), 1),
            ((0, 64, 5), 1),
            ((64, 64, 1), 32),
            ((4, 64, 0), 4),
        ];
        for ((configured, pool_max_connections, module_count), expected) in cases {
            assert_eq!(
                effective_workers(configured, pool_max_connections, module_count),
                expected,
                "configured {configured}, pool {pool_max_connections}, modules {module_count}"
            );
        }
    }

    #[test]
    fn a_failed_message_is_retried_soon_while_it_is_young() {
        // (attempts, age, longest delay) -> (attempts after it, delay), in seconds
        let cases = [
            ((0, 0.0, 30), (1, 1.0)),
            ((0, -60.0, 30), (1, 1.0)), // clocks of two instances can differ
            ((1, 20.0, 30), (1, 5.0)),
            ((1, 44.0, 30), (2, 11.0)),
            ((3, 116.0, 30), (4, 29.0)),
            ((4, 120.0, 30), (5, 30.0)), // from here on every attempt counts and waits the full delay
            ((9, 3600.0, 30), (10, 30.0)),
            ((0, 0.0, 1), (1, 1.0)),
            ((1, 0.0, 1), (2, 1.0)),
            ((1, 0.0, 0), (2, 0.0)),
        ];
        for ((attempts, age, longest), expected) in cases {
            assert_eq!(next_attempt(attempts, age, longest), expected, "age {age}");
        }
    }

    /// Nothing listens on its database's port, so every write fails.
    fn processor_without_a_database(dispatch_concurrency: usize) -> Arc<OutboxProcessor> {
        let mut routes = OutboxRoutes::default();
        routes.on("Fast", "Handler", async |_, _, _: serde_json::Value| Ok(()));
        routes.on("Slow", "Handler", async |_, _, _: serde_json::Value| {
            tokio::time::sleep(PATIENCE + Duration::from_millis(300)).await;
            Ok(())
        });
        routes.on("Panics", "Handler", async |_, _, _: serde_json::Value| {
            tokio::time::sleep(PATIENCE + Duration::from_millis(300)).await;
            panic!("a bug in the handler")
        });
        test_processor(routes, dispatch_concurrency, None)
    }

    fn test_processor(
        routes: OutboxRoutes,
        dispatch_concurrency: usize,
        span_sink: Option<SpanSink>,
    ) -> Arc<OutboxProcessor> {
        Arc::new(OutboxProcessor::new(
            sqlx::postgres::PgPoolOptions::new()
                .acquire_timeout(Duration::from_millis(50))
                .connect_lazy("postgres://unused@127.0.0.1:1/unused")
                .unwrap(),
            "tests",
            "TestsDbContext",
            routes,
            OutboxWakeupSignal::new(),
            OutboxOptions {
                dispatch_concurrency,
                ..OutboxOptions::default()
            },
            span_sink,
        ))
    }

    async fn is_left(processor: &Arc<OutboxProcessor>, event_type: &str) -> bool {
        let message = ClaimedMessage {
            id: Uuid::now_v7(),
            event_type: outbox_wire_name(event_type),
            content: serde_json::json!({}),
            trace_parent: None,
            occurred_on_utc: Utc::now(),
            attempt_count: 0,
        };
        match processor.dispatch_or_leave(message, Vec::new()).await {
            Dispatched::Left(_) => true,
            Dispatched::Finished(outcome) => {
                assert_eq!(outcome.result, Ok(()));
                assert_eq!(outcome.handlers_that_ran, ["Handler"]);
                false
            }
        }
    }

    #[tokio::test]
    async fn a_worker_leaves_a_slow_message_unless_the_next_one_must_wait_for_it() {
        let in_order = processor_without_a_database(1);
        let side_by_side = processor_without_a_database(2);
        let (waited, left, left_too) = tokio::join!(
            is_left(&in_order, "Slow"),
            is_left(&side_by_side, "Slow"),
            is_left(&side_by_side, "Panics"),
        );
        assert!(!waited && !in_order.is_busy());
        assert!(left && left_too && side_by_side.is_busy());
        assert!(!is_left(&side_by_side, "Fast").await);

        // A handler that panics and an outcome that can't be written both give their place back.
        tokio::time::timeout(Duration::from_secs(10), async {
            while side_by_side.is_busy() {
                tokio::time::sleep(Duration::from_millis(20)).await;
            }
        })
        .await
        .expect("a left message kept its place");
    }

    #[tokio::test]
    async fn a_message_this_process_still_handles_is_not_dispatched_again() {
        let processor = processor_without_a_database(2);
        let id = Uuid::now_v7();
        processor.left().insert(id);
        let message = ClaimedMessage {
            id,
            event_type: outbox_wire_name("Fast"),
            content: serde_json::json!({}),
            trace_parent: None,
            occurred_on_utc: Utc::now(),
            attempt_count: 0,
        };
        let dispatched = processor.dispatch_or_leave(message, Vec::new()).await;
        assert!(matches!(dispatched, Dispatched::Left(left) if left == id));
    }

    #[tokio::test]
    async fn renewing_and_giving_back_leases_survives_an_unreachable_database() {
        let processor = processor_without_a_database(2);
        processor.left().insert(Uuid::now_v7());
        let tasks = processor.spawn();
        tokio::time::sleep(LEASE_INTERVAL + Duration::from_millis(500)).await;
        assert!(tasks.iter().all(|task| !task.is_finished()));
        for task in &tasks {
            task.abort();
        }
        tokio::time::timeout(RELEASE_TIMEOUT * 2, processor.stop())
            .await
            .expect("the stop hung");
    }

    #[tokio::test]
    async fn the_number_of_messages_that_finish_on_their_own_is_limited() {
        let processor = processor_without_a_database(2);
        *processor.left() = std::iter::repeat_with(Uuid::now_v7)
            .take(MAX_LEFT)
            .collect();
        assert!(!is_left(&processor, "Slow").await);
        assert_eq!(processor.left().len(), MAX_LEFT);
    }
}
