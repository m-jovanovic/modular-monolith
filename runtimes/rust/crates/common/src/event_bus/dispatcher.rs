use std::collections::HashMap;
use std::panic::AssertUnwindSafe;
use std::sync::atomic::{AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use chrono::{DateTime, Utc};
use futures_util::FutureExt;
use serde::{Deserialize, Serialize};
use uuid::Uuid;

use super::in_memory::IN_MEMORY_TRANSPORT;
use super::{RawIntegrationEvent, Subscription};
use crate::domain::iso_utc;
use crate::metrics::{
    metrics, EVENT_BUS_DEAD_LETTERED, EVENT_BUS_DELIVERED, EVENT_BUS_PUBLISHED, EVENT_BUS_RETRIED,
};
use crate::telemetry::{
    unix_time_nanos, with_trace_parent, RecordedSpan, SpanKind, SpanSink, W3cTraceContext,
};

/// How many deliveries per consumer must be dead-lettered in a row before a subscription counts as
/// failing. Under load that takes about 4.5 seconds with the default retries, so a short outage is
/// still waited out.
const FAIL_FAST_AFTER: u64 = 20;

#[derive(Debug, Clone)]
pub struct EventBusOptions {
    pub channel_capacity: usize,
    pub max_delivery_attempts: u32,
    pub initial_retry_delay_ms: u64,
    /// Deliveries of one subscription handled at the same time; `1` handles them strictly in order.
    pub consumer_concurrency: usize,
}

impl Default for EventBusOptions {
    fn default() -> Self {
        Self {
            channel_capacity: 1024,
            max_delivery_attempts: 3,
            initial_retry_delay_ms: 75,
            consumer_concurrency: 4,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DeadLetterItem {
    pub id: Uuid,
    pub event_id: Uuid,
    pub topic_name: String,
    pub subscription_name: String,
    pub error_message: String,
    pub attempts: u32,
    #[serde(with = "iso_utc")]
    pub failed_at_utc: DateTime<Utc>,
}

struct StoredDeadLetter {
    item: DeadLetterItem,
    subscription: Arc<Subscription>,
    event: RawIntegrationEvent,
}

/// Runs a subscription's handler with retries and exponential backoff, and keeps the dead letters
/// of deliveries that exhausted their attempts so they can be listed and replayed. Shared by both
/// transports.
pub struct SubscriptionDispatcher {
    options: EventBusOptions,
    span_sink: Option<SpanSink>,
    dead_letters: Mutex<HashMap<(String, Uuid), StoredDeadLetter>>,
    in_flight: AtomicUsize,
    published: AtomicU64,
}

/// Counts one delivery as in flight until dropped, also when the caller gives up on it.
struct InFlight<'a>(&'a AtomicUsize);

impl<'a> InFlight<'a> {
    fn enter(count: &'a AtomicUsize) -> Self {
        count.fetch_add(1, Ordering::SeqCst);
        Self(count)
    }
}

impl Drop for InFlight<'_> {
    fn drop(&mut self) {
        self.0.fetch_sub(1, Ordering::SeqCst);
    }
}

impl SubscriptionDispatcher {
    pub fn new(options: EventBusOptions, span_sink: Option<SpanSink>) -> Self {
        Self {
            options,
            span_sink,
            dead_letters: Mutex::new(HashMap::new()),
            in_flight: AtomicUsize::new(0),
            published: AtomicU64::new(0),
        }
    }

    pub(crate) fn span_sink(&self) -> Option<&SpanSink> {
        self.span_sink.as_ref()
    }

    pub(crate) fn record_published(&self, topic: &str) {
        self.published.fetch_add(1, Ordering::SeqCst);
        metrics().add(EVENT_BUS_PUBLISHED, 1, &[("topic", topic)]);
    }

    fn count(name: &str, sub: &Subscription) {
        metrics().add(
            name,
            1,
            &[("topic", &sub.topic_name), ("subscription", &sub.name)],
        );
    }

    pub fn total_published(&self) -> u64 {
        self.published.load(Ordering::SeqCst)
    }

    pub fn in_flight(&self) -> usize {
        self.in_flight.load(Ordering::SeqCst)
    }

    /// Delivers `event` to one subscription. Returns the last error when every attempt failed; the
    /// event is then kept as a dead letter.
    pub async fn deliver(
        &self,
        subscription: &Arc<Subscription>,
        event: RawIntegrationEvent,
        transport: &str,
    ) -> Result<(), String> {
        let _in_flight = InFlight::enter(&self.in_flight);
        self.deliver_with_retry(subscription, &event, transport)
            .await
    }

    /// How often a delivery is tried. The in-memory bus keeps the publisher, and so the event's other
    /// subscribers, waiting while a delivery is retried. A subscription that fails every event
    /// therefore gets one attempt per delivery until one succeeds; the outbox delivers the event again
    /// later. With RabbitMQ nobody waits for the handler, so it always gets every attempt.
    fn attempts_for(&self, sub: &Subscription, transport: &str) -> u32 {
        let failing_from = FAIL_FAST_AFTER * self.options.consumer_concurrency.max(1) as u64;
        if transport == IN_MEMORY_TRANSPORT
            && sub.failed_in_a_row.load(Ordering::SeqCst) >= failing_from
        {
            return 1;
        }
        self.options.max_delivery_attempts.max(1)
    }

    async fn deliver_with_retry(
        &self,
        sub: &Arc<Subscription>,
        event: &RawIntegrationEvent,
        transport: &str,
    ) -> Result<(), String> {
        let max_attempts = self.attempts_for(sub, transport);
        let mut attempt = 1;
        loop {
            let parent = event
                .trace_parent
                .as_deref()
                .and_then(W3cTraceContext::parse_traceparent)
                .unwrap_or_else(W3cTraceContext::generate_root);
            let (ctx, parent_span_id) = parent.child_span();
            let start_ns = unix_time_nanos();
            // A panic counts as a failed attempt, so it cannot end the consumer.
            let handling = async { (sub.handler)(event.clone()).await };
            let result = AssertUnwindSafe(with_trace_parent(Some(ctx.to_traceparent()), handling))
                .catch_unwind()
                .await
                .unwrap_or_else(|_| Err("The subscription handler panicked.".into()));
            if let Some(sink) = &self.span_sink {
                sink.record_span(RecordedSpan {
                    trace_id: ctx.trace_id,
                    span_id: ctx.span_id,
                    parent_span_id: Some(parent_span_id),
                    name: format!("process {}", sub.name),
                    kind: SpanKind::Consumer,
                    start_time_unix_nano: start_ns,
                    end_time_unix_nano: unix_time_nanos(),
                    status_error: result.as_ref().err().cloned(),
                    attributes: vec![
                        ("messaging.system".into(), transport.to_string()),
                        ("messaging.destination.name".into(), sub.topic_name.clone()),
                        ("messaging.consumer.group.name".into(), sub.name.clone()),
                        ("messaging.message.id".into(), event.id.to_string()),
                        ("messaging.delivery.attempt".into(), attempt.to_string()),
                    ],
                });
            }

            match result {
                Ok(()) => {
                    sub.failed_in_a_row.store(0, Ordering::SeqCst);
                    sub.delivered.fetch_add(1, Ordering::SeqCst);
                    Self::count(EVENT_BUS_DELIVERED, sub);
                    if let Ok(mut letters) = self.dead_letters.lock() {
                        letters.remove(&(sub.name.clone(), event.id));
                    }
                    return Ok(());
                }
                Err(error) if attempt < max_attempts => {
                    sub.retried.fetch_add(1, Ordering::SeqCst);
                    Self::count(EVENT_BUS_RETRIED, sub);
                    let backoff_ms = self
                        .options
                        .initial_retry_delay_ms
                        .saturating_mul(1u64 << (attempt - 1).min(16));
                    tracing::warn!(
                        subscription = %sub.name,
                        event_id = %event.id,
                        attempt,
                        backoff_ms,
                        %error,
                        "Subscription delivery failed; retrying"
                    );
                    tokio::time::sleep(Duration::from_millis(backoff_ms)).await;
                    attempt += 1;
                }
                Err(error) => {
                    sub.failed_in_a_row.fetch_add(1, Ordering::SeqCst);
                    sub.dead_lettered.fetch_add(1, Ordering::SeqCst);
                    Self::count(EVENT_BUS_DEAD_LETTERED, sub);
                    tracing::error!(
                        subscription = %sub.name,
                        event_id = %event.id,
                        max_attempts,
                        %error,
                        "Subscription exhausted its delivery attempts; dead-lettered"
                    );
                    self.store_dead_letter(sub, event, error.clone(), attempt);
                    return Err(error);
                }
            }
        }
    }

    fn store_dead_letter(
        &self,
        sub: &Arc<Subscription>,
        event: &RawIntegrationEvent,
        error: String,
        attempts: u32,
    ) {
        let Ok(mut letters) = self.dead_letters.lock() else {
            return;
        };
        let key = (sub.name.clone(), event.id);
        // A redelivered event keeps its dead-letter id, so a replay link stays valid.
        let id = letters
            .get(&key)
            .map_or_else(Uuid::now_v7, |entry| entry.item.id);
        letters.insert(
            key,
            StoredDeadLetter {
                item: DeadLetterItem {
                    id,
                    event_id: event.id,
                    topic_name: sub.topic_name.clone(),
                    subscription_name: sub.name.clone(),
                    error_message: error,
                    attempts,
                    failed_at_utc: Utc::now(),
                },
                subscription: Arc::clone(sub),
                event: event.clone(),
            },
        );
    }

    /// Newest first.
    pub fn dead_letters(&self) -> Vec<DeadLetterItem> {
        let mut items: Vec<DeadLetterItem> = self
            .dead_letters
            .lock()
            .map(|letters| letters.values().map(|s| s.item.clone()).collect())
            .unwrap_or_default();
        items.sort_by_key(|d| std::cmp::Reverse(d.failed_at_utc));
        items
    }

    /// Runs a dead-lettered delivery again; `None` for an unknown id. The inbox makes this safe if the
    /// event was handled meanwhile. A success removes the dead letter, a failure keeps it and its id.
    pub async fn replay(
        &self,
        dead_letter_id: Uuid,
        transport: &str,
    ) -> Option<Result<(), String>> {
        let (subscription, event) = self.dead_letters.lock().ok().and_then(|letters| {
            letters
                .values()
                .find(|entry| entry.item.id == dead_letter_id)
                .map(|entry| (Arc::clone(&entry.subscription), entry.event.clone()))
        })?;
        Some(self.deliver(&subscription, event, transport).await)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::event_bus::{IntegrationEvent, Subscriptions};

    #[derive(Serialize, Deserialize)]
    struct Shipped;

    impl IntegrationEvent for Shipped {
        const EVENT_TYPE_NAME: &'static str = "ShippedIntegrationEvent";
        fn event_id(&self) -> Uuid {
            Uuid::nil()
        }
        fn occurred_on_utc(&self) -> DateTime<Utc> {
            DateTime::UNIX_EPOCH
        }
    }

    fn event() -> RawIntegrationEvent {
        RawIntegrationEvent {
            id: Uuid::now_v7(),
            event_type_name: Shipped::EVENT_TYPE_NAME.into(),
            topic_name: "shipped".into(),
            occurred_on_utc: DateTime::UNIX_EPOCH,
            payload: serde_json::Value::Null,
            trace_parent: None,
        }
    }

    fn dispatcher() -> SubscriptionDispatcher {
        let options = EventBusOptions {
            max_delivery_attempts: 2,
            initial_retry_delay_ms: 1,
            ..EventBusOptions::default()
        };
        SubscriptionDispatcher::new(options, None)
    }

    #[tokio::test]
    async fn a_panicking_handler_is_retried_and_dead_lettered() {
        let subscriptions = Subscriptions::default();
        subscriptions
            .subscribe::<Shipped, _, _>("panics", "Panics", |_| async { panic!("handler bug") });
        let dispatcher = dispatcher();
        let subscription = subscriptions.freeze().remove(0);
        let result = dispatcher.deliver(&subscription, event(), "test").await;
        assert!(result.unwrap_err().contains("panicked"));
        assert_eq!(dispatcher.dead_letters()[0].attempts, 2);
        assert_eq!(dispatcher.in_flight(), 0);
    }

    #[tokio::test]
    async fn an_abandoned_delivery_is_no_longer_in_flight() {
        let subscriptions = Subscriptions::default();
        subscriptions.subscribe::<Shipped, _, _>("hangs", "Hangs", |_| std::future::pending());
        let dispatcher = dispatcher();
        let subscription = subscriptions.freeze().remove(0);
        let delivery = dispatcher.deliver(&subscription, event(), "test");
        let abandoned = tokio::time::timeout(Duration::from_millis(5), delivery).await;
        assert!(abandoned.is_err());
        assert_eq!(dispatcher.in_flight(), 0);
    }
}
