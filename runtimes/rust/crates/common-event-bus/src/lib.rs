use std::collections::HashMap;
use std::sync::atomic::{AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex, OnceLock, RwLock};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use async_trait::async_trait;
use chrono::Utc;
use modular_monolith_common_application::{
    build_topic_name, with_trace_parent, DeadLetterItem, EventBus, EventBusDiagnostics,
    EventBusDiagnosticsSnapshot, IntegrationEvent, RawIntegrationEvent, RawIntegrationEventHandler,
    RecordedSpan, SpanKind, SpanSink, TopicSubscriptionTelemetry, W3cTraceContext,
};
use modular_monolith_common_domain::{AppError, AppResult};
use tokio::sync::{mpsc, oneshot};
use tokio::task::JoinHandle;
use uuid::Uuid;

#[derive(Debug, Clone)]
pub struct EventBusOptions {
    pub channel_capacity: usize,
    pub max_delivery_attempts: u32,
    pub initial_retry_delay_ms: u64,
}

impl Default for EventBusOptions {
    fn default() -> Self {
        Self {
            channel_capacity: 1024,
            max_delivery_attempts: 3,
            initial_retry_delay_ms: 75,
        }
    }
}

#[async_trait]
pub trait TypedIntegrationEventHandler<E: IntegrationEvent>: Send + Sync + 'static {
    async fn handle(&self, event: E) -> Result<(), String>;
}

struct TypedHandlerAdapter<E, H> {
    handler: Arc<H>,
    _marker: std::marker::PhantomData<fn() -> E>,
}

#[async_trait]
impl<E, H> RawIntegrationEventHandler for TypedHandlerAdapter<E, H>
where
    E: IntegrationEvent,
    H: TypedIntegrationEventHandler<E>,
{
    async fn handle_raw(&self, event: &RawIntegrationEvent) -> Result<(), String> {
        let typed: E = serde_json::from_value(event.payload.clone())
            .map_err(|e| format!("Failed to deserialize {}: {e}", E::EVENT_TYPE_NAME))?;
        self.handler.handle(typed).await
    }
}

struct Delivery {
    event: RawIntegrationEvent,
    acknowledged: oneshot::Sender<bool>,
}

struct SubscriptionChannel {
    topic_name: String,
    event_type_name: String,
    subscription_name: String,
    handler_type_name: String,
    handler: Arc<dyn RawIntegrationEventHandler>,
    sender: mpsc::Sender<Delivery>,
    receiver: Mutex<Option<mpsc::Receiver<Delivery>>>,
    pending_count: AtomicUsize,
    delivered_count: AtomicU64,
    retried_count: AtomicU64,
    dead_lettered_count: AtomicU64,
}

impl SubscriptionChannel {
    fn new(
        topic_name: String,
        event_type_name: String,
        subscription_name: String,
        handler_type_name: String,
        handler: Arc<dyn RawIntegrationEventHandler>,
        capacity: usize,
    ) -> Self {
        let bounded_cap = capacity.max(16);
        let (sender, receiver) = mpsc::channel(bounded_cap);
        Self {
            topic_name,
            event_type_name,
            subscription_name,
            handler_type_name,
            handler,
            sender,
            receiver: Mutex::new(Some(receiver)),
            pending_count: AtomicUsize::new(0),
            delivered_count: AtomicU64::new(0),
            retried_count: AtomicU64::new(0),
            dead_lettered_count: AtomicU64::new(0),
        }
    }

    async fn enqueue(&self, event: RawIntegrationEvent) -> AppResult<oneshot::Receiver<bool>> {
        let (acknowledged, receipt) = oneshot::channel();
        self.pending_count.fetch_add(1, Ordering::SeqCst);
        if let Err(err) = self
            .sender
            .send(Delivery {
                event,
                acknowledged,
            })
            .await
        {
            self.pending_count.fetch_sub(1, Ordering::SeqCst);
            return Err(AppError::failure(
                "EventBus.ChannelClosed",
                format!(
                    "Subscription channel '{}' closed: {err}",
                    self.subscription_name
                ),
            ));
        }
        Ok(receipt)
    }
}

#[derive(Clone)]
struct StoredDeadLetter {
    item: DeadLetterItem,
    channel: Arc<SubscriptionChannel>,
    envelope: RawIntegrationEvent,
}

pub struct SubscriptionRegistrar {
    capacity: usize,
    channels: Vec<Arc<SubscriptionChannel>>,
}

impl SubscriptionRegistrar {
    pub fn new(capacity: usize) -> Self {
        Self {
            capacity: capacity.max(16),
            channels: Vec::new(),
        }
    }

    pub fn subscribe_raw(
        &mut self,
        event_type_name: &str,
        subscription_name: &str,
        handler_type_name: &str,
        handler: Arc<dyn RawIntegrationEventHandler>,
    ) {
        let duplicate = self.channels.iter().any(|c| {
            c.event_type_name == event_type_name
                && c.subscription_name.eq_ignore_ascii_case(subscription_name)
        });
        if duplicate {
            return;
        }
        let topic_name = build_topic_name(event_type_name);
        self.channels.push(Arc::new(SubscriptionChannel::new(
            topic_name,
            event_type_name.to_string(),
            subscription_name.to_string(),
            handler_type_name.to_string(),
            handler,
            self.capacity,
        )));
    }

    pub fn subscribe<E, H>(
        &mut self,
        subscription_name: &str,
        handler_type_name: &str,
        handler: Arc<H>,
    ) where
        E: IntegrationEvent,
        H: TypedIntegrationEventHandler<E>,
    {
        let adapter = Arc::new(TypedHandlerAdapter::<E, H> {
            handler,
            _marker: std::marker::PhantomData,
        });
        self.subscribe_raw(
            E::EVENT_TYPE_NAME,
            subscription_name,
            handler_type_name,
            adapter,
        );
    }
}

pub struct ChannelEventBus {
    options: EventBusOptions,
    routes_by_topic: Arc<HashMap<String, Vec<Arc<SubscriptionChannel>>>>,
    all_channels: Vec<Arc<SubscriptionChannel>>,
    total_published: AtomicU64,
    active_in_flight: AtomicUsize,
    dead_letters: RwLock<HashMap<(Uuid, String), StoredDeadLetter>>,
    span_sink: Option<Arc<dyn SpanSink>>,
}

impl ChannelEventBus {
    pub fn from_registrar(
        registrar: SubscriptionRegistrar,
        options: EventBusOptions,
        span_sink: Option<Arc<dyn SpanSink>>,
    ) -> Arc<Self> {
        let mut routes: HashMap<String, Vec<Arc<SubscriptionChannel>>> = HashMap::new();
        for ch in &registrar.channels {
            routes
                .entry(ch.topic_name.clone())
                .or_default()
                .push(Arc::clone(ch));
        }

        Arc::new(Self {
            options,
            routes_by_topic: Arc::new(routes),
            all_channels: registrar.channels,
            total_published: AtomicU64::new(0),
            active_in_flight: AtomicUsize::new(0),
            dead_letters: RwLock::new(HashMap::new()),
            span_sink,
        })
    }

    pub fn start_consumers(self: &Arc<Self>) -> Vec<JoinHandle<()>> {
        let mut handles = Vec::with_capacity(self.all_channels.len());
        for subscription in &self.all_channels {
            let rx_opt = subscription
                .receiver
                .lock()
                .ok()
                .and_then(|mut guard| guard.take());
            if let Some(mut rx) = rx_opt {
                let bus = Arc::clone(self);
                let sub = Arc::clone(subscription);
                handles.push(tokio::spawn(async move {
                    while let Some(delivery) = rx.recv().await {
                        sub.pending_count.fetch_sub(1, Ordering::SeqCst);
                        bus.active_in_flight.fetch_add(1, Ordering::SeqCst);
                        let succeeded = bus.deliver_with_retry(&sub, delivery.event).await;
                        let _ = delivery.acknowledged.send(succeeded);
                        bus.active_in_flight.fetch_sub(1, Ordering::SeqCst);
                    }
                }));
            }
        }
        handles
    }

    async fn deliver_with_retry(
        &self,
        sub: &Arc<SubscriptionChannel>,
        envelope: RawIntegrationEvent,
    ) -> bool {
        let max_attempts = self.options.max_delivery_attempts.max(1);

        for attempt in 1..=max_attempts {
            let parent_ctx = envelope
                .trace_parent
                .as_deref()
                .and_then(W3cTraceContext::parse_traceparent)
                .unwrap_or_else(W3cTraceContext::generate_root);
            let (consumer_ctx, parent_span_id) = parent_ctx.child_span();
            let consumer_tp = consumer_ctx.to_traceparent();
            let start_ns = unix_time_nanos();

            let result =
                with_trace_parent(Some(consumer_tp), sub.handler.handle_raw(&envelope)).await;

            let end_ns = unix_time_nanos();
            match result {
                Ok(()) => {
                    sub.delivered_count.fetch_add(1, Ordering::SeqCst);
                    if let Some(sink) = &self.span_sink {
                        sink.record_span(RecordedSpan {
                            trace_id: consumer_ctx.trace_id,
                            span_id: consumer_ctx.span_id,
                            parent_span_id: Some(parent_span_id),
                            name: format!("process {}", sub.subscription_name),
                            kind: SpanKind::Consumer,
                            start_time_unix_nano: start_ns,
                            end_time_unix_nano: end_ns,
                            status_error: None,
                            attributes: vec![
                                (
                                    "messaging.system".into(),
                                    "modular_monolith.channels".into(),
                                ),
                                ("messaging.destination.name".into(), sub.topic_name.clone()),
                                (
                                    "messaging.consumer.group.name".into(),
                                    sub.subscription_name.clone(),
                                ),
                                ("messaging.message.id".into(), envelope.id.to_string()),
                                ("messaging.delivery.attempt".into(), attempt.to_string()),
                            ],
                        });
                    }
                    if let Ok(mut letters) = self.dead_letters.write() {
                        letters.remove(&(envelope.id, sub.subscription_name.clone()));
                    }
                    return true;
                }
                Err(err_msg) => {
                    if let Some(sink) = &self.span_sink {
                        sink.record_span(RecordedSpan {
                            trace_id: consumer_ctx.trace_id,
                            span_id: consumer_ctx.span_id,
                            parent_span_id: Some(parent_span_id),
                            name: format!("process {}", sub.subscription_name),
                            kind: SpanKind::Consumer,
                            start_time_unix_nano: start_ns,
                            end_time_unix_nano: end_ns,
                            status_error: Some(err_msg.clone()),
                            attributes: vec![
                                (
                                    "messaging.system".into(),
                                    "modular_monolith.channels".into(),
                                ),
                                ("messaging.destination.name".into(), sub.topic_name.clone()),
                                (
                                    "messaging.consumer.group.name".into(),
                                    sub.subscription_name.clone(),
                                ),
                                ("messaging.message.id".into(), envelope.id.to_string()),
                                ("messaging.delivery.attempt".into(), attempt.to_string()),
                            ],
                        });
                    }

                    if attempt < max_attempts {
                        sub.retried_count.fetch_add(1, Ordering::SeqCst);
                        let backoff_ms = self
                            .options
                            .initial_retry_delay_ms
                            .saturating_mul(1u64 << (attempt - 1));
                        tracing::warn!(
                            subscription = %sub.subscription_name,
                            event_id = %envelope.id,
                            attempt,
                            max_attempts,
                            backoff_ms,
                            error = %err_msg,
                            "Subscription delivery failed; retrying"
                        );
                        tokio::time::sleep(Duration::from_millis(backoff_ms)).await;
                    } else {
                        sub.dead_lettered_count.fetch_add(1, Ordering::SeqCst);
                        tracing::error!(
                            subscription = %sub.subscription_name,
                            event_id = %envelope.id,
                            max_attempts,
                            error = %err_msg,
                            "Subscription exhausted delivery attempts; moving to dead-letter queue"
                        );
                        if let Ok(mut letters) = self.dead_letters.write() {
                            let key = (envelope.id, sub.subscription_name.clone());
                            let id = letters
                                .get(&key)
                                .map_or_else(Uuid::new_v4, |entry| entry.item.id);
                            let item = DeadLetterItem {
                                id,
                                event_id: envelope.id,
                                topic_name: sub.topic_name.clone(),
                                subscription_name: sub.subscription_name.clone(),
                                error_message: err_msg,
                                attempts: attempt,
                                failed_at_utc: Utc::now(),
                            };
                            letters.insert(
                                key,
                                StoredDeadLetter {
                                    item,
                                    channel: Arc::clone(sub),
                                    envelope: envelope.clone(),
                                },
                            );
                        }
                    }
                }
            }
        }
        false
    }
}

#[async_trait]
impl EventBus for ChannelEventBus {
    async fn publish_raw(&self, mut event: RawIntegrationEvent) -> AppResult<()> {
        let topic_name = if event.topic_name.is_empty() {
            build_topic_name(&event.event_type_name)
        } else {
            event.topic_name.clone()
        };
        event.topic_name = topic_name.clone();

        self.total_published.fetch_add(1, Ordering::SeqCst);

        let Some(subscriptions) = self.routes_by_topic.get(&topic_name) else {
            return Ok(());
        };
        if subscriptions.is_empty() {
            return Ok(());
        }

        let start_ns = unix_time_nanos();
        let parent_ctx = event
            .trace_parent
            .as_deref()
            .and_then(W3cTraceContext::parse_traceparent)
            .unwrap_or_else(W3cTraceContext::generate_root);
        let (producer_ctx, parent_span_id) = parent_ctx.child_span();
        event.trace_parent = Some(producer_ctx.to_traceparent());

        let mut receipts = Vec::with_capacity(subscriptions.len());
        for sub in subscriptions {
            receipts.push(sub.enqueue(event.clone()).await?);
        }

        let end_ns = unix_time_nanos();
        if let Some(sink) = &self.span_sink {
            sink.record_span(RecordedSpan {
                trace_id: producer_ctx.trace_id,
                span_id: producer_ctx.span_id,
                parent_span_id: Some(parent_span_id),
                name: format!("publish {topic_name}"),
                kind: SpanKind::Producer,
                start_time_unix_nano: start_ns,
                end_time_unix_nano: end_ns,
                status_error: None,
                attributes: vec![
                    (
                        "messaging.system".into(),
                        "modular_monolith.channels".into(),
                    ),
                    ("messaging.destination.name".into(), topic_name),
                    ("messaging.message.id".into(), event.id.to_string()),
                    (
                        "messaging.destination.subscription.count".into(),
                        subscriptions.len().to_string(),
                    ),
                ],
            });
        }

        for receipt in receipts {
            if !receipt.await.unwrap_or(false) {
                return Err(AppError::failure(
                    "EventBus.Unacknowledged",
                    "Subscriber did not commit delivery",
                ));
            }
        }
        Ok(())
    }
}

#[async_trait]
impl EventBusDiagnostics for ChannelEventBus {
    fn get_snapshot(&self) -> EventBusDiagnosticsSnapshot {
        let mut subscriptions: Vec<TopicSubscriptionTelemetry> = self
            .all_channels
            .iter()
            .map(|c| TopicSubscriptionTelemetry {
                topic_name: c.topic_name.clone(),
                event_type_name: c.event_type_name.clone(),
                subscription_name: c.subscription_name.clone(),
                handler_type_name: c.handler_type_name.clone(),
                pending_messages: c.pending_count.load(Ordering::SeqCst),
                delivered_count: c.delivered_count.load(Ordering::SeqCst),
                retried_count: c.retried_count.load(Ordering::SeqCst),
                dead_lettered_count: c.dead_lettered_count.load(Ordering::SeqCst),
            })
            .collect();

        subscriptions.sort_by(|a, b| {
            a.topic_name
                .cmp(&b.topic_name)
                .then_with(|| a.subscription_name.cmp(&b.subscription_name))
        });

        let mut dead_letters: Vec<DeadLetterItem> = self
            .dead_letters
            .read()
            .map(|guard| guard.values().map(|s| s.item.clone()).collect())
            .unwrap_or_default();
        dead_letters.sort_by_key(|d| std::cmp::Reverse(d.failed_at_utc));

        let total_delivered = subscriptions.iter().map(|s| s.delivered_count).sum();
        let total_retried = subscriptions.iter().map(|s| s.retried_count).sum();
        let total_dead_lettered = subscriptions.iter().map(|s| s.dead_lettered_count).sum();

        EventBusDiagnosticsSnapshot {
            total_published: self.total_published.load(Ordering::SeqCst),
            total_delivered,
            total_retried,
            total_dead_lettered,
            active_in_flight: self.active_in_flight.load(Ordering::SeqCst),
            subscriptions,
            dead_letters,
        }
    }

    async fn replay_dead_letter(&self, dead_letter_id: Uuid) -> bool {
        let stored = self.dead_letters.write().ok().and_then(|mut letters| {
            let key = letters
                .iter()
                .find(|(_, entry)| entry.item.id == dead_letter_id)?
                .0
                .clone();
            letters.remove(&key)
        });
        if let Some(entry) = stored {
            entry.channel.enqueue(entry.envelope).await.is_ok()
        } else {
            false
        }
    }

    async fn wait_for_idle(&self, timeout: Duration) -> bool {
        let start = Instant::now();
        while start.elapsed() < timeout {
            let busy = self.active_in_flight.load(Ordering::SeqCst) > 0
                || self
                    .all_channels
                    .iter()
                    .any(|c| c.pending_count.load(Ordering::SeqCst) > 0);
            if !busy {
                tokio::time::sleep(Duration::from_millis(20)).await;
                let still_idle = self.active_in_flight.load(Ordering::SeqCst) == 0
                    && self
                        .all_channels
                        .iter()
                        .all(|c| c.pending_count.load(Ordering::SeqCst) == 0);
                if still_idle {
                    return true;
                }
            }
            tokio::time::sleep(Duration::from_millis(15)).await;
        }
        false
    }
}

fn unix_time_nanos() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_nanos() as u64)
        .unwrap_or(0)
}

#[derive(Default)]
pub struct LazyEventBus {
    inner: OnceLock<Arc<ChannelEventBus>>,
}

impl LazyEventBus {
    pub fn new() -> Arc<Self> {
        Arc::new(Self {
            inner: OnceLock::new(),
        })
    }

    pub fn bind(&self, bus: Arc<ChannelEventBus>) {
        let _ = self.inner.set(bus);
    }
}

#[async_trait]
impl EventBus for LazyEventBus {
    async fn publish_raw(&self, event: RawIntegrationEvent) -> AppResult<()> {
        let bus = self.inner.get().ok_or_else(|| {
            AppError::failure(
                "EventBus.NotInitialized",
                "EventBus routing table has not been frozen yet.",
            )
        })?;
        bus.publish_raw(event).await
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use chrono::DateTime;
    use modular_monolith_common_application::publish_integration_event;
    use serde::{Deserialize, Serialize};
    use std::sync::atomic::AtomicU32;

    #[derive(Debug, Clone, Serialize, Deserialize)]
    #[serde(rename_all = "camelCase")]
    struct SampleAlphaIntegrationEvent {
        id: Uuid,
        occurred_on_utc: DateTime<Utc>,
        value: String,
    }

    impl IntegrationEvent for SampleAlphaIntegrationEvent {
        const EVENT_TYPE_NAME: &'static str = "SampleAlphaIntegrationEvent";
        fn event_id(&self) -> Uuid {
            self.id
        }
        fn occurred_on_utc(&self) -> DateTime<Utc> {
            self.occurred_on_utc
        }
    }

    #[derive(Debug, Clone, Serialize, Deserialize)]
    #[serde(rename_all = "camelCase")]
    struct UnrelatedBetaIntegrationEvent {
        id: Uuid,
        occurred_on_utc: DateTime<Utc>,
    }

    impl IntegrationEvent for UnrelatedBetaIntegrationEvent {
        const EVENT_TYPE_NAME: &'static str = "UnrelatedBetaIntegrationEvent";
        fn event_id(&self) -> Uuid {
            self.id
        }
        fn occurred_on_utc(&self) -> DateTime<Utc> {
            self.occurred_on_utc
        }
    }

    struct CountingHandler {
        calls: AtomicU32,
        fail_until_call: u32,
    }

    #[async_trait]
    impl TypedIntegrationEventHandler<SampleAlphaIntegrationEvent> for CountingHandler {
        async fn handle(&self, _event: SampleAlphaIntegrationEvent) -> Result<(), String> {
            let current = self.calls.fetch_add(1, Ordering::SeqCst) + 1;
            if current <= self.fail_until_call {
                Err(format!("transient failure #{current}"))
            } else {
                Ok(())
            }
        }
    }

    struct BetaCounter {
        calls: AtomicU32,
    }

    #[async_trait]
    impl TypedIntegrationEventHandler<UnrelatedBetaIntegrationEvent> for BetaCounter {
        async fn handle(&self, _event: UnrelatedBetaIntegrationEvent) -> Result<(), String> {
            self.calls.fetch_add(1, Ordering::SeqCst);
            Ok(())
        }
    }

    #[tokio::test]
    async fn topic_routing_isolates_subscribers_retries_and_replays_dead_letters() {
        let healthy = Arc::new(CountingHandler {
            calls: AtomicU32::new(0),
            fail_until_call: 0,
        });
        // Fails 3 times -> dead-lettered on first publish, succeeds on replay (4th call)!
        let flaky = Arc::new(CountingHandler {
            calls: AtomicU32::new(0),
            fail_until_call: 3,
        });
        let unrelated = Arc::new(BetaCounter {
            calls: AtomicU32::new(0),
        });

        let mut registrar = SubscriptionRegistrar::new(32);
        registrar.subscribe::<SampleAlphaIntegrationEvent, _>(
            "mod-a.sample-alpha",
            "HealthyHandler",
            Arc::clone(&healthy),
        );
        registrar.subscribe::<SampleAlphaIntegrationEvent, _>(
            "mod-b.sample-alpha",
            "FlakyHandler",
            Arc::clone(&flaky),
        );
        registrar.subscribe::<UnrelatedBetaIntegrationEvent, _>(
            "mod-c.unrelated-beta",
            "BetaCounter",
            Arc::clone(&unrelated),
        );

        let bus = ChannelEventBus::from_registrar(
            registrar,
            EventBusOptions {
                channel_capacity: 32,
                max_delivery_attempts: 3,
                initial_retry_delay_ms: 5,
            },
            None,
        );
        let _handles = bus.start_consumers();

        publish_integration_event(
            bus.as_ref(),
            &SampleAlphaIntegrationEvent {
                id: Uuid::new_v4(),
                occurred_on_utc: Utc::now(),
                value: "hello".into(),
            },
        )
        .await
        .expect_err("one subscriber did not commit");

        assert!(bus.wait_for_idle(Duration::from_secs(3)).await);

        let snap = bus.get_snapshot();
        assert_eq!(snap.total_published, 1);
        assert_eq!(healthy.calls.load(Ordering::SeqCst), 1);
        assert_eq!(flaky.calls.load(Ordering::SeqCst), 3);
        assert_eq!(unrelated.calls.load(Ordering::SeqCst), 0);
        assert_eq!(snap.total_delivered, 1);
        assert_eq!(snap.total_retried, 2);
        assert_eq!(snap.total_dead_lettered, 1);
        assert_eq!(snap.dead_letters.len(), 1);

        let dl_id = snap.dead_letters[0].id;
        assert!(bus.replay_dead_letter(dl_id).await);
        assert!(bus.wait_for_idle(Duration::from_secs(3)).await);

        let snap_after = bus.get_snapshot();
        assert_eq!(snap_after.dead_letters.len(), 0);
        assert_eq!(snap_after.total_delivered, 2);
        assert_eq!(flaky.calls.load(Ordering::SeqCst), 4);
    }

    struct RecordingSpanSink(Mutex<Vec<RecordedSpan>>);

    impl SpanSink for RecordingSpanSink {
        fn record_span(&self, span: RecordedSpan) {
            self.0.lock().unwrap().push(span);
        }
    }

    #[tokio::test]
    async fn event_bus_records_spans_handles_lazy_bus_duplicates_and_edge_cases() {
        let defaults = EventBusOptions::default();
        assert_eq!(defaults.channel_capacity, 1024);

        let lazy = LazyEventBus::new();
        let uninitialized = lazy
            .publish_raw(RawIntegrationEvent {
                id: Uuid::new_v4(),
                event_type_name: "SampleAlphaIntegrationEvent".into(),
                topic_name: String::new(),
                occurred_on_utc: Utc::now(),
                payload: serde_json::json!({}),
                trace_parent: None,
            })
            .await;
        assert!(uninitialized.is_err());

        let sink = Arc::new(RecordingSpanSink(Mutex::new(Vec::new())));
        let healthy = Arc::new(CountingHandler {
            calls: AtomicU32::new(0),
            fail_until_call: 0,
        });
        let failing = Arc::new(CountingHandler {
            calls: AtomicU32::new(0),
            fail_until_call: 5,
        });

        let mut registrar = SubscriptionRegistrar::new(4);
        registrar.subscribe::<SampleAlphaIntegrationEvent, _>(
            "dup.sub",
            "Healthy",
            Arc::clone(&healthy),
        );
        // Duplicate subscription name is ignored
        registrar.subscribe::<SampleAlphaIntegrationEvent, _>(
            "DUP.SUB",
            "HealthyDup",
            Arc::clone(&healthy),
        );
        registrar.subscribe::<SampleAlphaIntegrationEvent, _>(
            "fail.sub",
            "Failing",
            Arc::clone(&failing),
        );

        let bus = ChannelEventBus::from_registrar(
            registrar,
            EventBusOptions {
                channel_capacity: 16,
                max_delivery_attempts: 2,
                initial_retry_delay_ms: 2,
            },
            Some(Arc::clone(&sink) as Arc<dyn SpanSink>),
        );
        lazy.bind(Arc::clone(&bus));
        let handles = bus.start_consumers();

        // Publish with empty topic_name -> falls back to build_topic_name
        lazy.publish_raw(RawIntegrationEvent {
            id: Uuid::new_v4(),
            event_type_name: "SampleAlphaIntegrationEvent".into(),
            topic_name: String::new(),
            occurred_on_utc: Utc::now(),
            payload: serde_json::json!({
                "id": Uuid::new_v4(),
                "occurredOnUtc": Utc::now(),
                "value": "traced"
            }),
            trace_parent: Some(W3cTraceContext::generate_root().to_traceparent()),
        })
        .await
        .expect_err("the failing subscriber did not acknowledge");

        // Publish to topic with no subscribers
        lazy.publish_raw(RawIntegrationEvent {
            id: Uuid::new_v4(),
            event_type_name: "NoSubscriberIntegrationEvent".into(),
            topic_name: "no-subscriber".into(),
            occurred_on_utc: Utc::now(),
            payload: serde_json::json!({}),
            trace_parent: None,
        })
        .await
        .expect("no-sub publish ok");

        // Publish malformed payload to exercise TypedHandlerAdapter deserialization error
        lazy.publish_raw(RawIntegrationEvent {
            id: Uuid::new_v4(),
            event_type_name: "SampleAlphaIntegrationEvent".into(),
            topic_name: "sample-alpha".into(),
            occurred_on_utc: Utc::now(),
            payload: serde_json::json!({ "wrong": true }),
            trace_parent: None,
        })
        .await
        .expect_err("malformed payload cannot be committed");

        assert!(bus.wait_for_idle(Duration::from_secs(3)).await);
        assert!(!bus.replay_dead_letter(Uuid::new_v4()).await);

        {
            let spans = sink.0.lock().unwrap();
            assert!(spans.iter().any(|s| s.kind == SpanKind::Producer));
            assert!(spans
                .iter()
                .any(|s| s.kind == SpanKind::Consumer && s.status_error.is_none()));
            assert!(spans
                .iter()
                .any(|s| s.kind == SpanKind::Consumer && s.status_error.is_some()));
        }

        // Abort consumers so channel receiver closes -> enqueue returns ChannelClosed error
        for h in handles {
            h.abort();
        }
        tokio::time::sleep(Duration::from_millis(20)).await;
        let closed = bus
            .publish_raw(RawIntegrationEvent {
                id: Uuid::new_v4(),
                event_type_name: "SampleAlphaIntegrationEvent".into(),
                topic_name: "sample-alpha".into(),
                occurred_on_utc: Utc::now(),
                payload: serde_json::json!({}),
                trace_parent: None,
            })
            .await;
        assert!(closed.is_err());
    }

    #[tokio::test]
    async fn wait_for_idle_returns_false_when_timeout_expires() {
        struct SlowHandler;
        #[async_trait]
        impl RawIntegrationEventHandler for SlowHandler {
            async fn handle_raw(&self, _event: &RawIntegrationEvent) -> Result<(), String> {
                tokio::time::sleep(Duration::from_millis(120)).await;
                Ok(())
            }
        }

        let mut registrar = SubscriptionRegistrar::new(16);
        registrar.subscribe_raw(
            "SlowIntegrationEvent",
            "slow.sub",
            "SlowHandler",
            Arc::new(SlowHandler),
        );
        let bus = ChannelEventBus::from_registrar(registrar, EventBusOptions::default(), None);
        let handles = bus.start_consumers();

        let publisher = Arc::clone(&bus);
        let pending = tokio::spawn(async move {
            publisher
                .publish_raw(RawIntegrationEvent {
                    id: Uuid::new_v4(),
                    event_type_name: "SlowIntegrationEvent".into(),
                    topic_name: "slow".into(),
                    occurred_on_utc: Utc::now(),
                    payload: serde_json::json!({}),
                    trace_parent: None,
                })
                .await
        });
        tokio::time::sleep(Duration::from_millis(10)).await;
        assert!(!pending.is_finished());

        assert!(!bus.wait_for_idle(Duration::from_millis(20)).await);
        pending.await.unwrap().expect("consumer acknowledged");
        assert!(bus.wait_for_idle(Duration::from_secs(2)).await);
        for h in handles {
            h.abort();
        }
    }
}
