use std::collections::HashMap;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex as StdMutex, OnceLock};
use std::time::{Duration, Instant};

use async_trait::async_trait;
use chrono::{DateTime, Utc};
use futures_util::StreamExt;
use lapin::message::Delivery;
use lapin::options::{
    BasicAckOptions, BasicCancelOptions, BasicConsumeOptions, BasicGetOptions, BasicNackOptions,
    BasicPublishOptions, BasicQosOptions, ConfirmSelectOptions, ExchangeDeclareOptions,
    QueueBindOptions, QueueDeclareOptions,
};
use lapin::types::{AMQPValue, FieldTable, LongString, ShortString};
use lapin::uri::AMQPUri;
use lapin::{
    BasicProperties, Channel, Confirmation, Connection, ConnectionProperties, ExchangeKind,
};
use tokio::sync::{Mutex, Semaphore};
use tokio::task::JoinHandle;
use uuid::Uuid;

use super::{EventBus, RawIntegrationEvent, Subscription, SubscriptionDispatcher, Subscriptions};
use crate::domain::{AppError, AppResult};
use crate::telemetry::{PublishSpan, W3cTraceContext};

const TRANSPORT: &str = "rabbitmq";

#[derive(Debug, Clone)]
pub struct RabbitMqOptions {
    pub connection_string: String,
    pub exchange: String,
}

impl Default for RabbitMqOptions {
    fn default() -> Self {
        Self {
            connection_string: "amqp://guest:guest@localhost:5672/%2f".into(),
            exchange: "integration-events".into(),
        }
    }
}

struct Connected {
    connection: Arc<Connection>,
    publishers: Vec<Channel>,
    inspect: Channel,
    consumers: Vec<(Channel, ShortString)>,
    /// Set when a consumer stream ends, for example because its queue was deleted.
    consumer_ended: Arc<AtomicBool>,
}

impl Connected {
    /// False once the connection, one of its channels or a consumer is gone.
    fn is_healthy(&self) -> bool {
        self.connection.status().connected()
            && self.publishers.iter().all(|ch| ch.status().connected())
            && self.inspect.status().connected()
            && !self.consumer_ended.load(Ordering::SeqCst)
    }

    /// Closes what is left of the connection, so the broker requeues its unacked deliveries.
    async fn close(self) {
        let closing = self.connection.close(200, "reconnecting".into());
        let _ = tokio::time::timeout(Duration::from_secs(2), closing).await;
    }
}

struct Inner {
    options: RabbitMqOptions,
    /// Prefetch and consumer loops per subscription queue.
    concurrency: u16,
    subscriptions: Arc<Subscriptions>,
    dispatcher: Arc<SubscriptionDispatcher>,
    subs: OnceLock<Vec<Arc<Subscription>>>,
    topics: OnceLock<HashMap<String, usize>>,
    publish_slots: Semaphore,
    state: Mutex<Option<Connected>>,
    unacked: AtomicUsize,
    stopping: AtomicBool,
}

/// Parses an AMQP URI. A bare trailing slash (`amqp://host:5672/`) means the default `/` virtual
/// host, as the .NET, Go, Node and Python clients read it, not the empty virtual host.
fn parse_connection_string(raw: &str) -> Result<AMQPUri, String> {
    let mut uri: AMQPUri = raw
        .parse()
        .map_err(|e| format!("EventBus:RabbitMq:ConnectionString is not a valid AMQP URI: {e}"))?;
    if uri.vhost.is_empty() {
        uri.vhost = "/".into();
    }
    Ok(uri)
}

/// Publishes to a durable topic exchange (routing key = topic) and consumes one durable queue per
/// subscription with manual acks, handling up to `concurrency` deliveries of a queue at the same
/// time (the prefetch). A delivery that exhausts its retries is nacked into the subscription's
/// dead-letter queue (`<subscription>.dead-letter`). Publisher confirms are on, so a publish only
/// succeeds once the broker has the message.
pub struct RabbitMqEventBus {
    inner: Arc<Inner>,
    supervisor: StdMutex<Option<JoinHandle<()>>>,
}

impl RabbitMqEventBus {
    pub fn new(
        options: RabbitMqOptions,
        subscriptions: Arc<Subscriptions>,
        dispatcher: Arc<SubscriptionDispatcher>,
        concurrency: usize,
    ) -> Self {
        Self {
            inner: Arc::new(Inner {
                options,
                concurrency: u16::try_from(concurrency.max(1)).unwrap_or(u16::MAX),
                subscriptions,
                dispatcher,
                subs: OnceLock::new(),
                topics: OnceLock::new(),
                publish_slots: Semaphore::new(64),
                state: Mutex::new(None),
                unacked: AtomicUsize::new(0),
                stopping: AtomicBool::new(false),
            }),
            supervisor: StdMutex::new(None),
        }
    }
}

impl Inner {
    fn dead_letter_exchange(&self) -> String {
        format!("{}.dead-letter", self.options.exchange)
    }

    fn subs(&self) -> &[Arc<Subscription>] {
        self.subs.get().map(Vec::as_slice).unwrap_or_default()
    }

    /// Keeps a connection open, reconnecting every 2 s while the broker is unreachable. A lost channel
    /// or consumer also reconnects, which declares the exchange and queues again.
    async fn supervise(self: Arc<Self>) {
        while !self.stopping.load(Ordering::SeqCst) {
            match self.connect().await {
                Ok(()) => {
                    tracing::info!(
                        exchange = %self.options.exchange,
                        subscriptions = self.subs().len(),
                        "RabbitMQ event bus consuming"
                    );
                    loop {
                        tokio::time::sleep(Duration::from_millis(500)).await;
                        if self.stopping.load(Ordering::SeqCst) {
                            return;
                        }
                        let lost = self.state.lock().await.take_if(|s| !s.is_healthy());
                        if let Some(lost) = lost {
                            tracing::warn!(
                                "RabbitMQ connection, channel or consumer lost; reconnecting"
                            );
                            lost.close().await;
                            break;
                        }
                    }
                }
                Err(error) => {
                    tracing::warn!(%error, "RabbitMQ is unreachable; retrying in 2s");
                    tokio::time::sleep(Duration::from_secs(2)).await;
                }
            }
        }
    }

    async fn connect(self: &Arc<Self>) -> Result<(), String> {
        let uri = parse_connection_string(&self.options.connection_string)?;
        self.open(uri).await.map_err(|e| e.to_string())
    }

    async fn open(self: &Arc<Self>, uri: AMQPUri) -> Result<(), lapin::Error> {
        let connection = Connection::connect_uri(uri, ConnectionProperties::default()).await?;
        let publish = confirmed_channel(&connection).await?;
        // Publish only after every subscription queue exists, so no event is routed to nowhere.
        self.declare_topology(&publish).await?;
        let inspect = connection.create_channel().await?;

        let consumer_ended = Arc::new(AtomicBool::new(false));
        let mut consumers = Vec::new();
        for sub in self.subs() {
            let channel = connection.create_channel().await?;
            channel
                .basic_qos(self.concurrency, BasicQosOptions::default())
                .await?;
            let tag = ShortString::from(format!("{}-{}", sub.name, Uuid::now_v7()));
            let consumer = channel
                .basic_consume(
                    sub.name.as_str().into(),
                    tag.clone(),
                    BasicConsumeOptions::default(),
                    FieldTable::default(),
                )
                .await?;
            // The loops share the one consumer and hold its lock only while waiting for the next
            // delivery. Each acks its own delivery after handling it, and the prefetch lets the
            // broker hand out one delivery per loop.
            // Lapin sends cancellation once. Fuse lets every worker see the end of the stream.
            let consumer = Arc::new(Mutex::new(consumer.fuse()));
            for _ in 0..self.concurrency {
                let inner = Arc::clone(self);
                let sub = Arc::clone(sub);
                let consumer = Arc::clone(&consumer);
                let consumer_ended = Arc::clone(&consumer_ended);
                tokio::spawn(async move {
                    loop {
                        let Some(Ok(delivery)) = consumer.lock().await.next().await else {
                            break;
                        };
                        inner.handle(&sub, delivery).await;
                    }
                    consumer_ended.store(true, Ordering::SeqCst);
                });
            }
            consumers.push((channel, tag));
        }

        *self.state.lock().await = Some(Connected {
            connection: Arc::new(connection),
            publishers: vec![publish],
            inspect,
            consumers,
            consumer_ended,
        });
        Ok(())
    }

    async fn declare_topology(&self, channel: &Channel) -> Result<(), lapin::Error> {
        let durable = ExchangeDeclareOptions {
            durable: true,
            ..ExchangeDeclareOptions::default()
        };
        channel
            .exchange_declare(
                self.options.exchange.as_str().into(),
                ExchangeKind::Topic,
                durable,
                FieldTable::default(),
            )
            .await?;
        let dead_letter_exchange = self.dead_letter_exchange();
        channel
            .exchange_declare(
                dead_letter_exchange.as_str().into(),
                ExchangeKind::Direct,
                durable,
                FieldTable::default(),
            )
            .await?;
        let durable_queue = QueueDeclareOptions {
            durable: true,
            ..QueueDeclareOptions::default()
        };
        for sub in self.subs() {
            let dead_letter_queue = dead_letter_queue(&sub.name);
            channel
                .queue_declare(
                    dead_letter_queue.as_str().into(),
                    durable_queue,
                    FieldTable::default(),
                )
                .await?;
            channel
                .queue_bind(
                    dead_letter_queue.as_str().into(),
                    dead_letter_exchange.as_str().into(),
                    sub.name.as_str().into(),
                    QueueBindOptions::default(),
                    FieldTable::default(),
                )
                .await?;
            let mut args = FieldTable::default();
            args.insert(
                "x-dead-letter-exchange".into(),
                AMQPValue::LongString(LongString::from(dead_letter_exchange.as_str())),
            );
            args.insert(
                "x-dead-letter-routing-key".into(),
                AMQPValue::LongString(LongString::from(sub.name.as_str())),
            );
            channel
                .queue_declare(sub.name.as_str().into(), durable_queue, args)
                .await?;
            channel
                .queue_bind(
                    sub.name.as_str().into(),
                    self.options.exchange.as_str().into(),
                    sub.topic_name.as_str().into(),
                    QueueBindOptions::default(),
                    FieldTable::default(),
                )
                .await?;
        }
        Ok(())
    }

    async fn handle(&self, sub: &Arc<Subscription>, delivery: Delivery) {
        self.unacked.fetch_add(1, Ordering::SeqCst);
        let delivered = match decode_delivery(sub, &delivery) {
            Ok(event) => self.dispatcher.deliver(sub, event, TRANSPORT).await.is_ok(),
            Err(error) => {
                tracing::error!(subscription = %sub.name, %error, "Unreadable message; dead-lettered");
                false
            }
        };
        let settled = if delivered {
            delivery.acker.ack(BasicAckOptions::default()).await
        } else {
            delivery
                .acker
                .nack(BasicNackOptions {
                    requeue: false,
                    ..BasicNackOptions::default()
                })
                .await
        };
        if let Err(error) = settled {
            tracing::warn!(subscription = %sub.name, %error, "RabbitMQ acknowledgement failed; the broker will redeliver");
        }
        self.unacked.fetch_sub(1, Ordering::SeqCst);
    }

    /// Lapin pairs returns with the next confirm on a channel. Reuse a channel only after
    /// its confirm, allowing independent publishers to wait for the broker concurrently.
    async fn publish_channel(&self, timeout: Duration) -> AppResult<(Arc<Connection>, Channel)> {
        let deadline = Instant::now() + timeout;
        loop {
            let available = self
                .state
                .lock()
                .await
                .as_mut()
                .filter(|s| s.is_healthy())
                .map(|s| (Arc::clone(&s.connection), s.publishers.pop()));
            if let Some((connection, publisher)) = available {
                let channel = match publisher {
                    Some(channel) => channel,
                    None => confirmed_channel(&connection)
                        .await
                        .map_err(|_| not_connected())?,
                };
                return Ok((connection, channel));
            }
            if Instant::now() >= deadline {
                return Err(not_connected());
            }
            tokio::time::sleep(Duration::from_millis(100)).await;
        }
    }

    /// The queue's ready messages, or zero while the broker is unreachable.
    async fn queue_depth(&self, queue: &str) -> usize {
        let inspect = match self.state.lock().await.as_ref() {
            Some(state) => state.inspect.clone(),
            None => return 0,
        };
        existing_queue_depth(&inspect, queue)
            .await
            .map_or(0, |depth| depth as usize)
    }
}

async fn confirmed_channel(connection: &Connection) -> Result<Channel, lapin::Error> {
    let channel = connection.create_channel().await?;
    channel
        .confirm_select(ConfirmSelectOptions::default())
        .await?;
    Ok(channel)
}

fn not_connected() -> AppError {
    AppError::failure("EventBus.Disconnected", "RabbitMQ is not connected.")
}

fn dead_letter_queue(subscription_name: &str) -> String {
    format!("{subscription_name}.dead-letter")
}

/// The ready messages of a queue; a queue that does not exist is an error and closes the channel.
async fn existing_queue_depth(channel: &Channel, queue: &str) -> Result<u32, lapin::Error> {
    let passive = QueueDeclareOptions {
        passive: true,
        ..QueueDeclareOptions::default()
    };
    channel
        .queue_declare(queue.into(), passive, FieldTable::default())
        .await
        .map(|q| q.message_count())
}

/// Publishes each dead letter to the subscription's own queue (not to its topic, which would reach
/// every subscriber) and acks it once the broker has the copy, counting it in `moved`. If anything
/// fails in between, the message is still in the dead-letter queue; at worst it is delivered twice,
/// which the inbox ignores.
async fn move_dead_letters(
    channel: &Channel,
    subscription_name: &str,
    moved: &mut usize,
) -> Result<(), String> {
    channel
        .confirm_select(ConfirmSelectOptions::default())
        .await
        .map_err(|e| e.to_string())?;
    let source = dead_letter_queue(subscription_name);
    let depth = existing_queue_depth(channel, &source)
        .await
        .map_err(|e| e.to_string())?;
    // With no copies to route, still report a missing destination.
    if depth == 0 {
        existing_queue_depth(channel, subscription_name)
            .await
            .map_err(|e| e.to_string())?;
        return Ok(());
    }
    // A queue can disappear between copies. A mandatory publish attaches any return to its confirm.
    let mandatory = BasicPublishOptions {
        mandatory: true,
        ..BasicPublishOptions::default()
    };
    // Only what is there now: a message that fails again comes back to this queue.
    for _ in 0..depth {
        let Some(message) = channel
            .basic_get(source.as_str().into(), BasicGetOptions::default())
            .await
            .map_err(|e| e.to_string())?
        else {
            break;
        };
        let delivery = message.delivery;
        let confirmation = channel
            .basic_publish(
                "".into(),
                subscription_name.into(),
                mandatory,
                &delivery.data,
                redriven_properties(&delivery.properties),
            )
            .await
            .map_err(|e| e.to_string())?
            .await
            .map_err(|e| e.to_string())?;
        if !matches!(confirmation, Confirmation::Ack(None)) {
            return Err(format!(
                "RabbitMQ did not confirm a routed copy to {subscription_name}."
            ));
        }
        let acked = delivery
            .acker
            .ack(BasicAckOptions::default())
            .await
            .map_err(|e| e.to_string())?;
        if !acked {
            return Err("The channel closed before a dead letter was acknowledged.".into());
        }
        *moved += 1;
    }
    Ok(())
}

/// What the publisher set, without the headers the broker added while dead-lettering.
fn redriven_properties(original: &BasicProperties) -> BasicProperties {
    let mut headers = FieldTable::default();
    if let Some(trace_parent) = original
        .headers()
        .as_ref()
        .and_then(|h| h.inner().get("traceparent"))
    {
        headers.insert("traceparent".into(), trace_parent.clone());
    }
    let mut properties = BasicProperties::default()
        .with_delivery_mode(2)
        .with_headers(headers);
    if let Some(message_id) = original.message_id() {
        properties = properties.with_message_id(message_id.clone());
    }
    if let Some(event_type) = original.kind() {
        properties = properties.with_type(event_type.clone());
    }
    if let Some(content_type) = original.content_type() {
        properties = properties.with_content_type(content_type.clone());
    }
    if let Some(timestamp) = original.timestamp() {
        properties = properties.with_timestamp(*timestamp);
    }
    properties
}

fn decode_delivery(sub: &Subscription, delivery: &Delivery) -> Result<RawIntegrationEvent, String> {
    let payload: serde_json::Value =
        serde_json::from_slice(&delivery.data).map_err(|e| e.to_string())?;
    let id = delivery
        .properties
        .message_id()
        .as_ref()
        .and_then(|m| Uuid::parse_str(m.as_str()).ok())
        .or_else(|| {
            payload
                .get("id")
                .and_then(|v| v.as_str())
                .and_then(|s| Uuid::parse_str(s).ok())
        })
        .ok_or("message has no event id")?;
    let occurred_on_utc = payload
        .get("occurredOnUtc")
        .and_then(|v| v.as_str())
        .and_then(|s| DateTime::parse_from_rfc3339(s).ok())
        .map_or_else(Utc::now, |d| d.with_timezone(&Utc));
    let trace_parent = delivery
        .properties
        .headers()
        .as_ref()
        .and_then(|h| h.inner().get("traceparent"))
        .and_then(|v| match v {
            AMQPValue::LongString(s) => Some(String::from_utf8_lossy(s.as_bytes()).into_owned()),
            _ => None,
        });
    Ok(RawIntegrationEvent {
        id,
        event_type_name: sub.event_type_name.clone(),
        topic_name: sub.topic_name.clone(),
        occurred_on_utc,
        payload,
        trace_parent,
    })
}

#[async_trait]
impl EventBus for RabbitMqEventBus {
    fn transport_name(&self) -> &'static str {
        TRANSPORT
    }

    async fn publish_raw(&self, event: RawIntegrationEvent) -> AppResult<()> {
        let inner = &self.inner;
        inner.dispatcher.record_published(&event.topic_name);
        let parent = W3cTraceContext::from_parent(event.trace_parent.as_deref());
        let topics = inner.topics.get().ok_or_else(not_connected)?;
        let subscriber_count = topics.get(&event.topic_name).copied().unwrap_or_default();
        let span = PublishSpan::start(
            inner.dispatcher.span_sink(),
            &parent,
            TRANSPORT,
            &event.topic_name,
            event.id,
            subscriber_count,
        );
        let result = async {
            let body = serde_json::to_vec(&event.payload)
                .map_err(|e| AppError::failure("EventBus.Serialize", e.to_string()))?;
            let mut headers = FieldTable::default();
            headers.insert(
                "traceparent".into(),
                AMQPValue::LongString(LongString::from(span.traceparent.as_str())),
            );
            let properties = BasicProperties::default()
                .with_message_id(event.id.to_string().into())
                .with_type(event.topic_name.as_str().into())
                .with_content_type("application/json".into())
                .with_delivery_mode(2)
                .with_timestamp(Utc::now().timestamp().max(0) as u64)
                .with_headers(headers);

            let _slot = inner
                .publish_slots
                .acquire()
                .await
                .map_err(|_| not_connected())?;
            let (connection, channel) = inner.publish_channel(Duration::from_secs(10)).await?;
            let options = BasicPublishOptions {
                mandatory: subscriber_count > 0,
                ..Default::default()
            };
            let result = match channel
                .basic_publish(
                    inner.options.exchange.as_str().into(),
                    event.topic_name.as_str().into(),
                    options,
                    &body,
                    properties,
                )
                .await
            {
                Ok(confirm) => confirm.await,
                Err(error) => Err(error),
            };
            if let Some(state) = inner
                .state
                .lock()
                .await
                .as_mut()
                .filter(|s| Arc::ptr_eq(&s.connection, &connection))
            {
                state.publishers.push(channel);
            }
            let confirmation =
                result.map_err(|e| AppError::failure("EventBus.PublishFailed", e.to_string()))?;
            if !matches!(confirmation, Confirmation::Ack(None)) {
                return Err(AppError::failure(
                    "EventBus.PublishRejected",
                    format!("RabbitMQ rejected or returned event {}.", event.id),
                ));
            }
            Ok(())
        }
        .await;
        span.finish(result)
    }

    async fn start(&self) -> AppResult<()> {
        if self
            .inner
            .subs
            .set(self.inner.subscriptions.freeze())
            .is_err()
        {
            return Ok(());
        }
        let mut counts = HashMap::new();
        for sub in self.inner.subs() {
            *counts.entry(sub.topic_name.clone()).or_default() += 1;
        }
        let _ = self.inner.topics.set(counts);
        let handle = tokio::spawn(Arc::clone(&self.inner).supervise());
        if let Ok(mut supervisor) = self.supervisor.lock() {
            *supervisor = Some(handle);
        }
        Ok(())
    }

    /// Stops consuming, lets in-flight handlers settle their acks (up to 5 s), then closes.
    async fn stop(&self) {
        let inner = &self.inner;
        inner.stopping.store(true, Ordering::SeqCst);
        if let Some(state) = inner.state.lock().await.as_ref() {
            for (channel, tag) in &state.consumers {
                let _ = channel
                    .basic_cancel(tag.clone(), BasicCancelOptions::default())
                    .await;
            }
        }
        let deadline = Instant::now() + Duration::from_secs(5);
        while inner.unacked.load(Ordering::SeqCst) > 0 && Instant::now() < deadline {
            tokio::time::sleep(Duration::from_millis(25)).await;
        }
        if let Some(state) = inner.state.lock().await.take() {
            let _ = state.connection.close(200, "shutdown".into()).await;
        }
        let handle = self.supervisor.lock().ok().and_then(|mut s| s.take());
        if let Some(handle) = handle {
            handle.abort();
        }
    }

    async fn pending_count(&self, subscription_name: &str) -> usize {
        // Unacked deliveries are counted by the dispatcher's in-flight gauge.
        self.inner.queue_depth(subscription_name).await
    }

    async fn dead_letter_count(&self, subscription_name: &str) -> usize {
        self.inner
            .queue_depth(&dead_letter_queue(subscription_name))
            .await
    }

    async fn redrive(&self, subscription_name: &str) -> AppResult<usize> {
        let connection = match self.inner.state.lock().await.as_ref() {
            Some(state) => Arc::clone(&state.connection),
            None => return Err(not_connected()),
        };
        let mut moved = 0;
        // A channel of its own: closing it returns every message that was not acked to its queue.
        // Dropping it does the same when the caller goes away in the middle.
        let result = match connection.create_channel().await {
            Ok(channel) => {
                let result = move_dead_letters(&channel, subscription_name, &mut moved).await;
                let _ = channel.close(200, "redrive finished".into()).await;
                result
            }
            Err(error) => Err(error.to_string()),
        };
        result.map(|()| moved).map_err(|error| {
            AppError::failure(
                "EventBus.RedriveFailed",
                format!("Stopped after moving {moved} messages: {error}"),
            )
        })
    }
}

#[cfg(test)]
mod broker_tests {
    use super::*;
    use crate::event_bus::{EventBusOptions, IntegrationEvent};

    #[derive(serde::Serialize, serde::Deserialize)]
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

    #[tokio::test]
    #[ignore = "needs APP_TEST_RABBITMQ_URL"]
    async fn a_deleted_queue_is_declared_and_consumed_again() {
        let connection_string =
            std::env::var("APP_TEST_RABBITMQ_URL").expect("APP_TEST_RABBITMQ_URL is set");
        let queue = format!("test-{}.deleted", Uuid::now_v7().simple());
        let subscriptions = Arc::new(Subscriptions::default());
        subscriptions.subscribe::<Shipped, _, _>(&queue, "Deleted", |_| async { Ok(()) });
        let options = RabbitMqOptions {
            connection_string,
            exchange: queue.clone(),
        };
        let dispatcher = Arc::new(SubscriptionDispatcher::new(
            EventBusOptions::default(),
            None,
        ));
        let bus = RabbitMqEventBus::new(options, subscriptions, dispatcher, 1);
        bus.start().await.unwrap();
        let (_, channel) = bus
            .inner
            .publish_channel(Duration::from_secs(10))
            .await
            .unwrap();
        channel
            .queue_delete(queue.as_str().into(), Default::default())
            .await
            .unwrap();

        let deadline = Instant::now() + Duration::from_secs(10);
        loop {
            tokio::time::sleep(Duration::from_millis(100)).await;
            let state = bus.inner.state.lock().await;
            // Probing the deleted queue too soon would itself close the inspection channel
            // and trigger a reconnect, hiding a missed consumer cancellation.
            if let Some(connected) = state
                .as_ref()
                .filter(|s| !channel.status().connected() && s.is_healthy())
            {
                let passive = QueueDeclareOptions {
                    passive: true,
                    ..QueueDeclareOptions::default()
                };
                let found = connected
                    .inspect
                    .queue_declare(queue.as_str().into(), passive, FieldTable::default())
                    .await;
                if found.is_ok_and(|q| q.consumer_count() == 1) {
                    break;
                }
            }
            assert!(
                Instant::now() < deadline,
                "the queue was not consumed again"
            );
        }
        cleanup(&bus, &[&queue, &dead_letter_queue(&queue)]).await;
    }

    fn test_bus(exchange: &str, subscriptions: Arc<Subscriptions>) -> RabbitMqEventBus {
        let connection_string =
            std::env::var("APP_TEST_RABBITMQ_URL").expect("APP_TEST_RABBITMQ_URL is set");
        RabbitMqEventBus::new(
            RabbitMqOptions {
                connection_string,
                exchange: exchange.into(),
            },
            subscriptions,
            Arc::new(SubscriptionDispatcher::new(Default::default(), None)),
            2,
        )
    }

    async fn cleanup(bus: &RabbitMqEventBus, queues: &[&str]) {
        bus.stop().await;
        let exchange = bus.inner.options.exchange.as_str();
        let uri = parse_connection_string(&bus.inner.options.connection_string).unwrap();
        let connection = Connection::connect_uri(uri, Default::default())
            .await
            .unwrap();
        let channel = connection.create_channel().await.unwrap();
        for name in queues {
            channel
                .queue_delete((*name).into(), Default::default())
                .await
                .unwrap();
        }
        for name in [exchange, &format!("{exchange}.dead-letter")] {
            channel
                .exchange_delete(name.into(), Default::default())
                .await
                .unwrap();
        }
    }

    #[tokio::test]
    #[ignore = "needs APP_TEST_RABBITMQ_URL"]
    async fn redrive_requeues_the_original_when_a_confirmed_copy_is_returned() {
        let name = format!("test-{}.orphan", Uuid::now_v7());
        let bus = test_bus(&name, Arc::new(Subscriptions::default()));
        bus.inner.connect().await.unwrap();
        let (_, channel) = bus.inner.publish_channel(Duration::ZERO).await.unwrap();
        let source = dead_letter_queue(&name);
        channel
            .queue_declare(
                source.as_str().into(),
                QueueDeclareOptions::durable(),
                FieldTable::default(),
            )
            .await
            .unwrap();
        assert!(
            bus.redrive(&name).await.is_err(),
            "empty source, missing destination"
        );
        channel
            .queue_declare(
                name.as_str().into(),
                QueueDeclareOptions::durable(),
                FieldTable::default(),
            )
            .await
            .unwrap();
        channel
            .basic_publish(
                "".into(),
                source.as_str().into(),
                BasicPublishOptions::default(),
                b"orphan",
                BasicProperties::default(),
            )
            .await
            .unwrap()
            .await
            .unwrap();
        channel
            .queue_delete(name.as_str().into(), Default::default())
            .await
            .unwrap();

        let error = bus.redrive(&name).await.unwrap_err();
        assert_eq!(error.code, "EventBus.RedriveFailed");
        // RabbitMQ can finish requeuing the original after the redrive channel has closed.
        tokio::time::timeout(Duration::from_secs(10), async {
            while existing_queue_depth(&channel, &source).await.unwrap() == 0 {
                tokio::time::sleep(Duration::from_millis(20)).await;
            }
        })
        .await
        .expect("the original message was never requeued");
        assert_eq!(bus.dead_letter_count(&name).await, 1);
        let original = channel
            .basic_get(source.as_str().into(), BasicGetOptions::default())
            .await
            .unwrap()
            .unwrap();
        assert!(original.delivery.redelivered);
        assert_eq!(original.delivery.data, b"orphan");
        cleanup(&bus, &[&source]).await;
    }

    #[tokio::test]
    #[ignore = "needs APP_TEST_RABBITMQ_URL"]
    async fn concurrent_publishes_check_their_own_routes() {
        let exchange = format!("test-{}", Uuid::now_v7());
        let shipped = format!("{exchange}.shipped");
        let paid = format!("{exchange}.paid");
        let subscriptions = Arc::new(Subscriptions::default());
        subscriptions.subscribe::<Shipped, _, _>(&shipped, "Shipped", |_| async { Ok(()) });
        subscriptions.add(
            "PaidIntegrationEvent",
            &paid,
            "Paid",
            Arc::new(|_| Box::pin(async { Ok(()) })),
        );
        let bus = test_bus(&exchange, subscriptions);
        bus.start().await.unwrap();
        let event = |topic: &str| RawIntegrationEvent {
            id: Uuid::nil(),
            event_type_name: topic.into(),
            topic_name: topic.into(),
            occurred_on_utc: DateTime::UNIX_EPOCH,
            payload: serde_json::Value::Null,
            trace_parent: None,
        };
        bus.publish_raw(event("no-subscribers")).await.unwrap();
        let (_, channel) = bus.inner.publish_channel(Duration::ZERO).await.unwrap();
        channel
            .queue_unbind(
                shipped.as_str().into(),
                exchange.as_str().into(),
                "shipped".into(),
                FieldTable::default(),
            )
            .await
            .unwrap();

        // Same event ID, different routes. Only the missing binding should fail.
        let results = futures_util::future::join_all(
            (0..16).map(|i| bus.publish_raw(event(if i % 2 == 0 { "shipped" } else { "paid" }))),
        )
        .await;
        for (index, result) in results.into_iter().enumerate() {
            if index % 2 == 0 {
                assert_eq!(result.unwrap_err().code, "EventBus.PublishRejected");
            } else {
                result.unwrap();
            }
        }

        // Losing the exchange closes the publisher. Recovery must restore the binding too.
        channel
            .exchange_delete(exchange.as_str().into(), Default::default())
            .await
            .unwrap();
        assert!(bus.publish_raw(event("shipped")).await.is_err());
        bus.publish_raw(event("shipped")).await.unwrap();
        cleanup(
            &bus,
            &[
                &shipped,
                &paid,
                &dead_letter_queue(&shipped),
                &dead_letter_queue(&paid),
            ],
        )
        .await;
    }
}

#[cfg(test)]
mod uri_tests {
    use super::parse_connection_string;

    #[test]
    fn trailing_slash_and_encoded_slash_both_mean_the_default_vhost() {
        for raw in [
            "amqp://guest:guest@rabbit:5672/",
            "amqp://guest:guest@rabbit:5672/%2f",
            "amqp://guest:guest@rabbit:5672",
        ] {
            assert_eq!(parse_connection_string(raw).unwrap().vhost, "/", "{raw}");
        }
        assert_eq!(
            parse_connection_string("amqp://rabbit/orders")
                .unwrap()
                .vhost,
            "orders"
        );
        assert!(parse_connection_string("not a uri").is_err());
    }
}
