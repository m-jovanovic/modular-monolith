//! Idempotent integration event consumers.
//!
//! Claim-first: the handler's transaction first inserts the consumer receipt into
//! `<schema>.inbox_message_consumers` with `ON CONFLICT DO NOTHING`, and records the message in the same
//! statement when the receipt is new. No new receipt means another delivery already handled the event,
//! so it is skipped. The primary key is the lock: a
//! concurrent duplicate blocks on the insert until the first transaction commits (then skips) or
//! rolls back (then runs). The handler's writes and outbox rows commit in the same transaction.

use std::future::Future;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;

use sqlx::{AssertSqlSafe, PgPool};
use tokio::sync::Mutex;

use crate::database::{qualified_table, scope_module_tx, OutboxWakeupSignal, SharedModuleTx};
use crate::domain::AppResult;
use crate::event_bus::{IntegrationEvent, Subscriptions};
use crate::telemetry::{
    current_trace_parent, unix_time_nanos, with_trace_parent, RecordedSpan, SpanKind, SpanSink,
    W3cTraceContext,
};

/// A module's inbox: subscribes handlers so each event runs at most once per subscription.
#[derive(Clone)]
pub struct Inbox {
    pool: PgPool,
    schema: &'static str,
    wakeup: OutboxWakeupSignal,
    span_sink: Option<SpanSink>,
}

impl Inbox {
    pub fn new(
        pool: PgPool,
        schema: &'static str,
        wakeup: OutboxWakeupSignal,
        span_sink: Option<SpanSink>,
    ) -> Self {
        Self {
            pool,
            schema,
            wakeup,
            span_sink,
        }
    }

    /// Subscribes `handler` under `name`; the subscription name doubles as the consumer receipt.
    pub fn subscribe<M, E, F, Fut>(
        &self,
        subscriptions: &Subscriptions,
        module: &Arc<M>,
        name: &'static str,
        handler_type_name: &str,
        handler: F,
    ) where
        E: IntegrationEvent,
        M: Send + Sync + 'static,
        F: Fn(Arc<M>, E) -> Fut + Send + Sync + 'static,
        Fut: Future<Output = AppResult<()>> + Send + 'static,
    {
        let inbox = self.clone();
        // The module owns the bus. Only active deliveries should keep the module alive.
        let module = Arc::downgrade(module);
        let handler = Arc::new(handler);
        subscriptions.subscribe::<E, _, _>(name, handler_type_name, move |event: E| {
            let inbox = inbox.clone();
            let module = module.upgrade();
            let handler = Arc::clone(&handler);
            async move {
                let module = module.ok_or_else(|| format!("Module for {name} has stopped"))?;
                inbox.consume(name, event, |e| handler(module, e)).await
            }
        });
    }

    /// Runs `handler` once for `(event id, consumer)`; returns `Ok` for a duplicate.
    pub async fn consume<E, F, Fut>(
        &self,
        consumer: &'static str,
        event: E,
        handler: F,
    ) -> Result<(), String>
    where
        E: IntegrationEvent,
        F: FnOnce(E) -> Fut,
        Fut: Future<Output = AppResult<()>>,
    {
        let parent = current_trace_parent()
            .as_deref()
            .and_then(W3cTraceContext::parse_traceparent)
            .unwrap_or_else(W3cTraceContext::generate_root);
        let (ctx, parent_span_id) = parent.child_span();
        let start_ns = unix_time_nanos();
        let event_id = event.event_id();

        let outcome = self
            .claim_and_run(consumer, event, handler, ctx.to_traceparent())
            .await;

        if let Some(sink) = &self.span_sink {
            let mut attributes = vec![
                ("messaging.inbox.consumer".into(), consumer.to_string()),
                ("messaging.message.id".into(), event_id.to_string()),
            ];
            if matches!(outcome, Ok(false)) {
                attributes.push(("messaging.inbox.duplicate_skipped".into(), "true".into()));
            }
            sink.record_span(RecordedSpan {
                trace_id: ctx.trace_id,
                span_id: ctx.span_id,
                parent_span_id: Some(parent_span_id),
                name: format!("inbox.consume {consumer}"),
                kind: SpanKind::Internal,
                start_time_unix_nano: start_ns,
                end_time_unix_nano: unix_time_nanos(),
                status_error: outcome.as_ref().err().cloned(),
                attributes,
            });
        }
        outcome.map(|_| ())
    }

    /// `Ok(true)` when the handler ran and committed, `Ok(false)` for a duplicate.
    async fn claim_and_run<E, F, Fut>(
        &self,
        consumer: &'static str,
        event: E,
        handler: F,
        traceparent: String,
    ) -> Result<bool, String>
    where
        E: IntegrationEvent,
        F: FnOnce(E) -> Fut,
        Fut: Future<Output = AppResult<()>>,
    {
        let mut tx = self.pool.begin().await.map_err(|e| e.to_string())?;
        let content = serde_json::to_value(&event).map_err(|e| e.to_string())?;
        let claimed: bool = sqlx::query_scalar(AssertSqlSafe(format!(
            "WITH claim AS ( \
               INSERT INTO {} (inbox_message_id, name) VALUES ($1, $2) \
               ON CONFLICT DO NOTHING RETURNING inbox_message_id \
             ), record AS ( \
               INSERT INTO {} (id, type, content, occurred_on_utc, processed_on_utc) \
               SELECT inbox_message_id, $3::text, $4::jsonb, $5::timestamptz, now() FROM claim \
               ON CONFLICT (id) DO NOTHING) \
             SELECT EXISTS (SELECT 1 FROM claim)",
            qualified_table(self.schema, "inbox_message_consumers"),
            qualified_table(self.schema, "inbox_messages")
        )))
        .bind(event.event_id())
        .bind(consumer)
        .bind(crate::event_bus::build_topic_name(E::EVENT_TYPE_NAME))
        .bind(&content)
        .bind(event.occurred_on_utc())
        .fetch_one(&mut *tx)
        .await
        .map_err(|e| e.to_string())?;
        if !claimed {
            let _ = tx.rollback().await;
            return Ok(false);
        }

        let shared = Arc::new(SharedModuleTx {
            schema: self.schema,
            tx: Mutex::new(Some(tx)),
            wrote_outbox: AtomicBool::new(false),
        });
        let result = scope_module_tx(
            Arc::clone(&shared),
            with_trace_parent(Some(traceparent), handler(event)),
        )
        .await;

        let tx = shared.tx.lock().await.take();
        match (result, tx) {
            (Ok(()), Some(tx)) => {
                tx.commit().await.map_err(|e| e.to_string())?;
                if shared.wrote_outbox.load(Ordering::SeqCst) {
                    self.wakeup.pulse();
                }
                Ok(true)
            }
            (Ok(()), None) => Ok(true),
            (Err(error), tx) => {
                if let Some(tx) = tx {
                    let _ = tx.rollback().await;
                }
                Err(error.to_string())
            }
        }
    }
}
