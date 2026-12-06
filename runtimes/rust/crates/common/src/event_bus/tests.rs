use std::sync::atomic::{AtomicU32, Ordering};
use std::sync::Arc;
use std::time::Duration;

use chrono::{DateTime, Utc};
use serde::{Deserialize, Serialize};
use uuid::Uuid;

use super::*;
use crate::telemetry::{with_trace_parent, SpanKind, W3cTraceContext};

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

fn alpha(value: &str) -> SampleAlphaIntegrationEvent {
    SampleAlphaIntegrationEvent {
        id: Uuid::new_v4(),
        occurred_on_utc: Utc::now(),
        value: value.into(),
    }
}

/// Counts calls; fails until `fail_until` calls have happened.
fn counter(subscriptions: &Subscriptions, name: &str, fail_until: u32) -> Arc<AtomicU32> {
    let calls = Arc::new(AtomicU32::new(0));
    let seen = Arc::clone(&calls);
    subscriptions.subscribe::<SampleAlphaIntegrationEvent, _, _>(name, "Counter", move |_e| {
        let n = seen.fetch_add(1, Ordering::SeqCst) + 1;
        async move {
            if n <= fail_until {
                Err(format!("transient failure #{n}"))
            } else {
                Ok(())
            }
        }
    });
    calls
}

fn config(transport: EventBusTransport, attempts: u32) -> EventBusConfig {
    EventBusConfig {
        transport,
        options: EventBusOptions {
            channel_capacity: 32,
            max_delivery_attempts: attempts,
            initial_retry_delay_ms: 5,
        },
        rabbitmq: RabbitMqOptions {
            connection_string: std::env::var("APP_TEST_RABBITMQ_URL").unwrap_or_default(),
            exchange: format!("test-{}", Uuid::new_v4()),
            prefetch_count: 1,
        },
    }
}

#[test]
fn topic_names_and_transport_names_parse() {
    assert_eq!(
        build_topic_name("UserRegisteredIntegrationEvent"),
        "user-registered"
    );
    assert_eq!(
        build_topic_name("OrderStockReservedIntegrationEvent"),
        "order-stock-reserved"
    );
    assert_eq!(build_topic_name("CustomEvent"), "custom-event");
    assert_eq!(build_topic_name("IntegrationEvent"), "integration-event");
    assert_eq!(
        EventBusTransport::parse("").unwrap(),
        EventBusTransport::InMemory
    );
    assert_eq!(
        EventBusTransport::parse("InMemory").unwrap(),
        EventBusTransport::InMemory
    );
    assert_eq!(
        EventBusTransport::parse("RabbitMq").unwrap(),
        EventBusTransport::RabbitMq
    );
    assert!(EventBusTransport::parse("kafka").is_err());
    assert_eq!(EventBusOptions::default().channel_capacity, 1024);
    assert_eq!(RabbitMqOptions::default().exchange, "integration-events");
}

#[test]
#[should_panic(expected = "registered twice")]
fn duplicate_subscription_names_are_rejected() {
    let subscriptions = Subscriptions::default();
    counter(&subscriptions, "dup.sub", 0);
    counter(&subscriptions, "DUP.SUB", 0);
}

#[tokio::test]
#[should_panic(expected = "after the event bus started")]
async fn subscribing_after_start_is_rejected() {
    let runtime = create_event_bus(config(EventBusTransport::InMemory, 1), None);
    runtime.bus.start().await.unwrap();
    counter(&runtime.subscriptions, "late.sub", 0);
}

#[tokio::test]
async fn in_memory_routes_by_topic_retries_and_replays_dead_letters() {
    let sink = SpanSink::in_memory();
    let runtime = create_event_bus(config(EventBusTransport::InMemory, 3), Some(sink.clone()));
    let healthy = counter(&runtime.subscriptions, "mod-a.sample-alpha", 0);
    // Fails 3 times -> dead-lettered on the first publish, succeeds on replay (4th call).
    let flaky = counter(&runtime.subscriptions, "mod-b.sample-alpha", 3);
    let unrelated = Arc::new(AtomicU32::new(0));
    let seen = Arc::clone(&unrelated);
    runtime
        .subscriptions
        .subscribe::<UnrelatedBetaIntegrationEvent, _, _>(
            "mod-c.unrelated-beta",
            "Beta",
            move |_| {
                seen.fetch_add(1, Ordering::SeqCst);
                async { Ok(()) }
            },
        );

    let not_started = publish_integration_event(runtime.bus.as_ref(), &alpha("early")).await;
    assert_eq!(not_started.unwrap_err().code, "EventBus.NotStarted");

    runtime.bus.start().await.unwrap();
    runtime.bus.start().await.unwrap();
    let traced = W3cTraceContext::generate_root().to_traceparent();
    let failed = with_trace_parent(
        Some(traced),
        publish_integration_event(runtime.bus.as_ref(), &alpha("hello")),
    )
    .await;
    assert_eq!(failed.unwrap_err().code, "EventBus.DeadLettered");
    assert!(
        runtime
            .diagnostics
            .wait_for_idle(Duration::from_secs(3))
            .await
    );

    let snap = runtime.diagnostics.snapshot().await;
    assert_eq!(snap.transport, "in-memory");
    assert_eq!(snap.total_published, 1);
    assert_eq!(
        (
            snap.total_delivered,
            snap.total_retried,
            snap.total_dead_lettered
        ),
        (1, 2, 1)
    );
    assert_eq!(healthy.load(Ordering::SeqCst), 1);
    assert_eq!(flaky.load(Ordering::SeqCst), 3);
    assert_eq!(unrelated.load(Ordering::SeqCst), 0);

    let letters = runtime.diagnostics.dead_letters();
    assert_eq!(letters.len(), 1);
    assert_eq!(letters[0].subscription_name, "mod-b.sample-alpha");
    assert_eq!(letters[0].attempts, 3);
    assert!(!runtime.diagnostics.replay_dead_letter(Uuid::new_v4()).await);
    assert!(runtime.diagnostics.replay_dead_letter(letters[0].id).await);
    assert!(runtime.diagnostics.dead_letters().is_empty());
    assert_eq!(flaky.load(Ordering::SeqCst), 4);

    // No subscribers for a topic is fine; a malformed payload cannot be committed.
    runtime
        .bus
        .publish_raw(RawIntegrationEvent {
            id: Uuid::new_v4(),
            event_type_name: "NobodyIntegrationEvent".into(),
            topic_name: "nobody".into(),
            occurred_on_utc: Utc::now(),
            payload: serde_json::json!({}),
            trace_parent: None,
        })
        .await
        .expect("no subscribers");
    let malformed = runtime
        .bus
        .publish_raw(RawIntegrationEvent {
            id: Uuid::new_v4(),
            event_type_name: "SampleAlphaIntegrationEvent".into(),
            topic_name: "sample-alpha".into(),
            occurred_on_utc: Utc::now(),
            payload: serde_json::json!({ "wrong": true }),
            trace_parent: None,
        })
        .await;
    assert!(malformed.is_err());

    let spans = sink.recorded();
    assert!(spans.iter().any(|s| s.kind == SpanKind::Producer));
    assert!(spans
        .iter()
        .any(|s| s.kind == SpanKind::Consumer && s.status_error.is_none()));
    assert!(spans
        .iter()
        .any(|s| s.kind == SpanKind::Consumer && s.status_error.is_some()));

    runtime.bus.stop().await;
    tokio::time::sleep(Duration::from_millis(20)).await;
    let stopped = publish_integration_event(runtime.bus.as_ref(), &alpha("late")).await;
    assert_eq!(stopped.unwrap_err().code, "EventBus.Stopped");
}

#[tokio::test]
async fn wait_for_idle_returns_false_while_a_handler_runs() {
    let runtime = create_event_bus(config(EventBusTransport::InMemory, 1), None);
    runtime
        .subscriptions
        .subscribe::<SampleAlphaIntegrationEvent, _, _>("slow.sub", "Slow", |_| async {
            tokio::time::sleep(Duration::from_millis(120)).await;
            Ok(())
        });
    runtime.bus.start().await.unwrap();
    let bus = Arc::clone(&runtime.bus);
    let pending =
        tokio::spawn(async move { publish_integration_event(bus.as_ref(), &alpha("slow")).await });
    tokio::time::sleep(Duration::from_millis(10)).await;
    assert!(
        !runtime
            .diagnostics
            .wait_for_idle(Duration::from_millis(20))
            .await
    );
    pending.await.unwrap().expect("handler committed");
    assert!(
        runtime
            .diagnostics
            .wait_for_idle(Duration::from_secs(2))
            .await
    );
    runtime.bus.stop().await;
}

/// Runs against a real broker when `APP_TEST_RABBITMQ_URL` is set (CI and `verify.sh` start one).
#[tokio::test]
async fn rabbitmq_delivers_retries_and_dead_letters_through_the_broker() {
    if std::env::var("APP_TEST_RABBITMQ_URL")
        .unwrap_or_default()
        .is_empty()
    {
        return;
    }
    let runtime = create_event_bus(config(EventBusTransport::RabbitMq, 2), None);
    let suffix = Uuid::new_v4().simple().to_string();
    let healthy_name: &'static str = Box::leak(format!("test-{suffix}.healthy").into_boxed_str());
    let poison_name: &'static str = Box::leak(format!("test-{suffix}.poison").into_boxed_str());
    let healthy = counter(&runtime.subscriptions, healthy_name, 0);
    let poison = counter(&runtime.subscriptions, poison_name, u32::MAX);
    runtime.bus.start().await.unwrap();

    // A publish is confirmed by the broker, not by the subscribers.
    publish_integration_event(runtime.bus.as_ref(), &alpha("via broker"))
        .await
        .expect("publisher confirm");
    let deadline = std::time::Instant::now() + Duration::from_secs(15);
    while (healthy.load(Ordering::SeqCst) < 1 || poison.load(Ordering::SeqCst) < 2)
        && std::time::Instant::now() < deadline
    {
        tokio::time::sleep(Duration::from_millis(50)).await;
    }
    assert!(
        runtime
            .diagnostics
            .wait_for_idle(Duration::from_secs(10))
            .await
    );
    assert_eq!(healthy.load(Ordering::SeqCst), 1);
    assert_eq!(poison.load(Ordering::SeqCst), 2);

    let snap = runtime.diagnostics.snapshot().await;
    assert_eq!(snap.transport, "rabbitmq");
    assert_eq!(snap.total_dead_lettered, 1);
    let letters = runtime.diagnostics.dead_letters();
    assert_eq!(letters.len(), 1);
    assert!(runtime.diagnostics.replay_dead_letter(letters[0].id).await);
    assert_eq!(poison.load(Ordering::SeqCst), 4);
    runtime.bus.stop().await;
}
