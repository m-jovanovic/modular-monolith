//! W3C trace context propagation and span export (OTLP/HTTP JSON).

use std::future::Future;
use std::sync::{Arc, Mutex as StdMutex};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use tokio::sync::{mpsc, Notify};
use tokio::task::JoinHandle;

#[derive(Debug, Clone)]
pub struct RecordedSpan {
    pub trace_id: String,
    pub span_id: String,
    pub parent_span_id: Option<String>,
    pub name: String,
    pub kind: SpanKind,
    pub start_time_unix_nano: u64,
    pub end_time_unix_nano: u64,
    pub status_error: Option<String>,
    pub attributes: Vec<(String, String)>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SpanKind {
    Internal = 1,
    Server = 2,
    Client = 3,
    Producer = 4,
    Consumer = 5,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct W3cTraceContext {
    pub trace_id: String,
    pub span_id: String,
    pub flags: String,
}

impl W3cTraceContext {
    pub fn generate_root() -> Self {
        Self {
            trace_id: format!("{:032x}", rand::random_range(1..=u128::MAX)),
            span_id: new_span_id(),
            flags: "01".to_string(),
        }
    }

    /// Continues the trace of `trace_parent`, or starts a new one when it is missing or unreadable.
    pub fn from_parent(trace_parent: Option<&str>) -> Self {
        trace_parent
            .and_then(Self::parse_traceparent)
            .unwrap_or_else(Self::generate_root)
    }

    pub fn parse_traceparent(raw: &str) -> Option<Self> {
        let trimmed = raw.trim();
        let parts: Vec<&str> = trimmed.split('-').collect();
        let [version, trace_id, span_id, flags] = parts[..] else {
            return None;
        };
        let is_hex = |part: &str, len: usize| {
            part.len() == len && part.bytes().all(|b| b.is_ascii_hexdigit())
        };
        let is_id = |part: &str, len: usize| is_hex(part, len) && part.bytes().any(|b| b != b'0');
        (is_hex(version, 2) && is_id(trace_id, 32) && is_id(span_id, 16) && is_hex(flags, 2)).then(
            || Self {
                trace_id: trace_id.to_ascii_lowercase(),
                span_id: span_id.to_ascii_lowercase(),
                flags: flags.to_ascii_lowercase(),
            },
        )
    }

    pub fn child_span(&self) -> (Self, String) {
        let parent_span_id = self.span_id.clone();
        let child = Self {
            trace_id: self.trace_id.clone(),
            span_id: new_span_id(),
            flags: self.flags.clone(),
        };
        (child, parent_span_id)
    }

    pub fn to_traceparent(&self) -> String {
        format!("00-{}-{}-{}", self.trace_id, self.span_id, self.flags)
    }
}

fn new_span_id() -> String {
    format!("{:016x}", rand::random_range(1..=u64::MAX))
}

tokio::task_local! {
    static TASK_TRACE_PARENT: Option<String>;
}

pub fn current_trace_parent() -> Option<String> {
    TASK_TRACE_PARENT.try_with(|tp| tp.clone()).ok().flatten()
}

pub async fn with_trace_parent<F, T>(trace_parent: Option<String>, fut: F) -> T
where
    F: Future<Output = T>,
{
    TASK_TRACE_PARENT.scope(trace_parent, fut).await
}

/// Where finished spans go: an OTLP/HTTP exporter in production, an in-memory buffer in tests.
#[derive(Clone)]
pub struct SpanSink {
    target: Arc<SinkTarget>,
}

enum SinkTarget {
    Otlp {
        spans: mpsc::Sender<RecordedSpan>,
        stop: Arc<Notify>,
        exporter: StdMutex<Option<JoinHandle<()>>>,
    },
    Memory(StdMutex<Vec<RecordedSpan>>),
}

impl SpanSink {
    /// Keeps spans in memory; read them back with [`SpanSink::recorded`].
    pub fn in_memory() -> Self {
        Self {
            target: Arc::new(SinkTarget::Memory(StdMutex::new(Vec::new()))),
        }
    }

    pub fn record_span(&self, span: RecordedSpan) {
        match self.target.as_ref() {
            SinkTarget::Otlp { spans, .. } => {
                let _ = spans.try_send(span);
            }
            SinkTarget::Memory(spans) => {
                if let Ok(mut spans) = spans.lock() {
                    spans.push(span);
                }
            }
        }
    }

    pub fn recorded(&self) -> Vec<RecordedSpan> {
        match self.target.as_ref() {
            SinkTarget::Memory(spans) => spans.lock().map(|s| s.clone()).unwrap_or_default(),
            SinkTarget::Otlp { .. } => Vec::new(),
        }
    }

    /// Exports what is still buffered and stops the exporter, waiting up to 5 s for the collector.
    pub async fn shutdown(&self) {
        let SinkTarget::Otlp { stop, exporter, .. } = self.target.as_ref() else {
            return;
        };
        stop.notify_one();
        let task = exporter.lock().ok().and_then(|mut task| task.take());
        if let Some(task) = task {
            let _ = tokio::time::timeout(Duration::from_secs(5), task).await;
        }
    }

    /// Ships spans, logs and metrics to `<endpoint>/v1/{traces,logs,metrics}` as OTLP JSON from a
    /// background task: spans and logs every second (or per 64), metrics every `metric_interval`.
    /// Log records come from [`OtlpLogLayer`], which this exporter connects to.
    pub fn otlp_http(
        service_name: String,
        raw_endpoint: &str,
        metric_interval: Duration,
    ) -> Option<Self> {
        let trimmed = raw_endpoint.trim().trim_end_matches('/');
        if trimmed.is_empty() {
            return None;
        }
        let base_url = trimmed.trim_end_matches("/v1/traces").to_string();
        let client = reqwest::Client::builder()
            .timeout(Duration::from_secs(3))
            .build()
            .ok()?;

        crate::metrics::metrics().set_recording(true);
        let (sender, mut spans) = mpsc::channel::<RecordedSpan>(2048);
        let (log_sender, mut logs) = mpsc::channel::<serde_json::Value>(2048);
        if let Ok(mut slot) = LOG_SENDER.lock() {
            *slot = Some(log_sender);
        }

        let stop = Arc::new(Notify::new());
        let stopped = Arc::clone(&stop);
        let exporter = tokio::spawn(async move {
            let exporter = OtlpHttpClient {
                client,
                base_url,
                resource: serde_json::json!({ "attributes": [
                    { "key": "service.name", "value": { "stringValue": service_name } },
                    { "key": "telemetry.sdk.language", "value": { "stringValue": "rust" } }
                ]}),
            };
            let mut span_batch: Vec<RecordedSpan> = Vec::with_capacity(64);
            let mut log_batch: Vec<serde_json::Value> = Vec::with_capacity(64);
            let mut flush_tick = tokio::time::interval(Duration::from_secs(1));
            let mut metric_tick =
                tokio::time::interval(metric_interval.max(Duration::from_millis(100)));
            metric_tick.tick().await;
            loop {
                tokio::select! {
                    span = spans.recv() => {
                        let Some(span) = span else { break };
                        span_batch.push(span);
                        if span_batch.len() >= 64 {
                            exporter.spans(&mut span_batch).await;
                        }
                    }
                    Some(log) = logs.recv() => {
                        log_batch.push(log);
                        if log_batch.len() >= 64 {
                            exporter.logs(&mut log_batch).await;
                        }
                    }
                    _ = flush_tick.tick() => {
                        exporter.spans(&mut span_batch).await;
                        exporter.logs(&mut log_batch).await;
                    }
                    _ = metric_tick.tick() => exporter.metrics().await,
                    () = stopped.notified() => break,
                }
            }
            while let Ok(span) = spans.try_recv() {
                span_batch.push(span);
            }
            while let Ok(log) = logs.try_recv() {
                log_batch.push(log);
            }
            exporter.spans(&mut span_batch).await;
            exporter.logs(&mut log_batch).await;
            exporter.metrics().await;
        });

        Some(Self {
            target: Arc::new(SinkTarget::Otlp {
                spans: sender,
                stop,
                exporter: StdMutex::new(Some(exporter)),
            }),
        })
    }
}

struct OtlpHttpClient {
    client: reqwest::Client,
    base_url: String,
    resource: serde_json::Value,
}

const SCOPE_NAME: &str = "ModularMonolith.Rust";

impl OtlpHttpClient {
    async fn post(&self, path: &str, payload: serde_json::Value) {
        let _ = self
            .client
            .post(format!("{}{path}", self.base_url))
            .json(&payload)
            .send()
            .await;
    }

    async fn spans(&self, batch: &mut Vec<RecordedSpan>) {
        if batch.is_empty() {
            return;
        }
        let payload = build_otlp_json_payload(&self.resource, batch);
        batch.clear();
        self.post("/v1/traces", payload).await;
    }

    async fn logs(&self, batch: &mut Vec<serde_json::Value>) {
        if batch.is_empty() {
            return;
        }
        let records = std::mem::take(batch);
        self.post(
            "/v1/logs",
            serde_json::json!({ "resourceLogs": [{
                "resource": self.resource,
                "scopeLogs": [{ "scope": { "name": SCOPE_NAME }, "logRecords": records }]
            }]}),
        )
        .await;
    }

    async fn metrics(&self) {
        let collected = crate::metrics::metrics().collect(unix_time_nanos());
        if collected.is_empty() {
            return;
        }
        self.post(
            "/v1/metrics",
            serde_json::json!({ "resourceMetrics": [{
                "resource": self.resource,
                "scopeMetrics": [{ "scope": { "name": SCOPE_NAME }, "metrics": collected }]
            }]}),
        )
        .await;
    }
}

/// Where [`OtlpLogLayer`] sends records; set by [`SpanSink::otlp_http`].
static LOG_SENDER: StdMutex<Option<mpsc::Sender<serde_json::Value>>> = StdMutex::new(None);

/// A `tracing` layer that turns every event into an OTLP log record carrying the task's trace and
/// span ids. It does nothing until an OTLP exporter is configured.
pub struct OtlpLogLayer;

#[derive(Default)]
struct LogFields {
    message: String,
    attributes: Vec<serde_json::Value>,
}

impl tracing::field::Visit for LogFields {
    fn record_str(&mut self, field: &tracing::field::Field, value: &str) {
        self.record(field.name(), value.to_string());
    }

    fn record_debug(&mut self, field: &tracing::field::Field, value: &dyn std::fmt::Debug) {
        self.record(field.name(), format!("{value:?}"));
    }
}

impl LogFields {
    fn record(&mut self, name: &str, value: String) {
        if name == "message" {
            self.message = value;
        } else {
            self.attributes
                .push(serde_json::json!({ "key": name, "value": { "stringValue": value } }));
        }
    }
}

fn otlp_severity(level: tracing::Level) -> (u8, &'static str) {
    match level {
        tracing::Level::ERROR => (17, "ERROR"),
        tracing::Level::WARN => (13, "WARN"),
        tracing::Level::INFO => (9, "INFO"),
        tracing::Level::DEBUG => (5, "DEBUG"),
        tracing::Level::TRACE => (1, "TRACE"),
    }
}

fn otlp_log_record(
    level: tracing::Level,
    target: &str,
    fields: LogFields,
    trace_parent: Option<&str>,
) -> serde_json::Value {
    let now = unix_time_nanos().to_string();
    let (severity_number, severity_text) = otlp_severity(level);
    let mut attributes = fields.attributes;
    attributes.push(serde_json::json!({ "key": "log.target", "value": { "stringValue": target } }));
    let mut record = serde_json::json!({
        "timeUnixNano": now,
        "observedTimeUnixNano": now,
        "severityNumber": severity_number,
        "severityText": severity_text,
        "body": { "stringValue": fields.message },
        "attributes": attributes
    });
    if let Some(ctx) = trace_parent.and_then(W3cTraceContext::parse_traceparent) {
        record["traceId"] = serde_json::Value::String(ctx.trace_id);
        record["spanId"] = serde_json::Value::String(ctx.span_id);
    }
    record
}

impl<S: tracing::Subscriber> tracing_subscriber::Layer<S> for OtlpLogLayer {
    fn on_event(
        &self,
        event: &tracing::Event<'_>,
        _ctx: tracing_subscriber::layer::Context<'_, S>,
    ) {
        let Some(sender) = LOG_SENDER.lock().ok().and_then(|slot| slot.clone()) else {
            return;
        };
        let mut fields = LogFields::default();
        event.record(&mut fields);
        let metadata = event.metadata();
        let record = otlp_log_record(
            *metadata.level(),
            metadata.target(),
            fields,
            current_trace_parent().as_deref(),
        );
        let _ = sender.try_send(record);
    }
}

fn build_otlp_json_payload(
    resource: &serde_json::Value,
    spans: &[RecordedSpan],
) -> serde_json::Value {
    let otlp_spans: Vec<serde_json::Value> = spans
        .iter()
        .map(|s| {
            let status = match &s.status_error {
                Some(msg) => serde_json::json!({ "code": 2, "message": msg }),
                None => serde_json::json!({ "code": 1 }),
            };

            let mut obj = serde_json::json!({
                "traceId": s.trace_id,
                "spanId": s.span_id,
                "name": s.name,
                "kind": s.kind as u8,
                "startTimeUnixNano": s.start_time_unix_nano.to_string(),
                "endTimeUnixNano": s.end_time_unix_nano.to_string(),
                "attributes": crate::metrics::otlp_attributes(&s.attributes),
                "status": status
            });
            if let Some(parent) = &s.parent_span_id {
                obj["parentSpanId"] = serde_json::Value::String(parent.clone());
            }
            obj
        })
        .collect();

    serde_json::json!({
        "resourceSpans": [{
            "resource": resource,
            "scopeSpans": [{
                "scope": { "name": SCOPE_NAME },
                "spans": otlp_spans
            }]
        }]
    })
}

pub fn unix_time_nanos() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_nanos() as u64)
        .unwrap_or(0)
}

/// Subscribers need the span ID before publication, but the outcome is known only after the receipt.
pub(crate) struct PublishSpan<'a> {
    pub traceparent: String,
    recording: Option<(&'a SpanSink, RecordedSpan)>,
}

impl<'a> PublishSpan<'a> {
    pub fn start(
        sink: Option<&'a SpanSink>,
        parent: &W3cTraceContext,
        transport: &str,
        topic: &str,
        event_id: uuid::Uuid,
        subscriber_count: usize,
    ) -> Self {
        let (ctx, parent_span_id) = parent.child_span();
        let traceparent = ctx.to_traceparent();
        let recording = sink.map(|sink| {
            (
                sink,
                RecordedSpan {
                    trace_id: ctx.trace_id,
                    span_id: ctx.span_id,
                    parent_span_id: Some(parent_span_id),
                    name: format!("publish {topic}"),
                    kind: SpanKind::Producer,
                    start_time_unix_nano: unix_time_nanos(),
                    end_time_unix_nano: 0,
                    status_error: None,
                    attributes: vec![
                        ("messaging.system".into(), transport.to_string()),
                        ("messaging.destination.name".into(), topic.to_string()),
                        ("messaging.message.id".into(), event_id.to_string()),
                        (
                            "messaging.destination.subscription.count".into(),
                            subscriber_count.to_string(),
                        ),
                    ],
                },
            )
        });
        Self {
            traceparent,
            recording,
        }
    }

    pub fn finish(mut self, result: crate::domain::AppResult<()>) -> crate::domain::AppResult<()> {
        if let Some((sink, mut span)) = self.recording.take() {
            span.end_time_unix_nano = unix_time_nanos();
            span.status_error = result.as_ref().err().map(|error| error.code.clone());
            sink.record_span(span);
        }
        result
    }
}

impl Drop for PublishSpan<'_> {
    fn drop(&mut self) {
        if let Some((sink, mut span)) = self.recording.take() {
            span.end_time_unix_nano = unix_time_nanos();
            span.status_error = Some("Publish cancelled".into());
            sink.record_span(span);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Every OTLP exporter replaces the process-wide log sender, so tests that create one run one at a time.
    static EXPORTER_TESTS: tokio::sync::Mutex<()> = tokio::sync::Mutex::const_new(());

    fn span(name: &str, kind: SpanKind, error: Option<&str>) -> RecordedSpan {
        RecordedSpan {
            trace_id: "0123456789abcdef0123456789abcdef".into(),
            span_id: "0123456789abcdef".into(),
            parent_span_id: Some("fedcba9876543210".into()),
            name: name.into(),
            kind,
            start_time_unix_nano: 100,
            end_time_unix_nano: 200,
            status_error: error.map(str::to_string),
            attributes: vec![("k".into(), "v".into())],
        }
    }

    #[test]
    fn w3c_traceparent_roundtrips_and_creates_child() {
        let root = W3cTraceContext::generate_root();
        let parsed = W3cTraceContext::parse_traceparent(&root.to_traceparent()).expect("valid");
        assert_eq!(parsed.trace_id, root.trace_id);
        let (child, parent_span) = parsed.child_span();
        assert_eq!(parent_span, root.span_id);
        assert_eq!(child.trace_id, root.trace_id);
        assert_ne!(child.span_id, root.span_id);
        for invalid in [
            "invalid",
            "0-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01",
            "00-00000000000000000000000000000000-00f067aa0ba902b7-01",
            "00-4bf92f3577b34da6a3ce929d0e0e4736-0000000000000000-01",
            "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-zz",
        ] {
            assert!(
                W3cTraceContext::parse_traceparent(invalid).is_none(),
                "{invalid}"
            );
        }
    }

    #[test]
    fn log_records_map_levels_fields_and_trace_context() {
        let levels = [
            (tracing::Level::ERROR, 17, "ERROR"),
            (tracing::Level::WARN, 13, "WARN"),
            (tracing::Level::INFO, 9, "INFO"),
            (tracing::Level::DEBUG, 5, "DEBUG"),
            (tracing::Level::TRACE, 1, "TRACE"),
        ];
        for (level, number, text) in levels {
            assert_eq!(otlp_severity(level), (number, text));
        }
        let mut fields = LogFields::default();
        fields.record("message", "stock is low".into());
        fields.record("sku", "GPU-1".into());
        let tp = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";
        let record = otlp_log_record(tracing::Level::WARN, "inventory", fields, Some(tp));
        assert_eq!(record["severityNumber"], 13);
        assert_eq!(record["body"]["stringValue"], "stock is low");
        assert_eq!(record["traceId"], "4bf92f3577b34da6a3ce929d0e0e4736");
        assert_eq!(record["spanId"], "00f067aa0ba902b7");
        assert_eq!(record["attributes"][0]["key"], "sku");
        assert_eq!(record["attributes"][1]["value"]["stringValue"], "inventory");
        let untraced = otlp_log_record(tracing::Level::INFO, "t", LogFields::default(), None);
        assert!(untraced.get("traceId").is_none());
    }

    #[tokio::test]
    async fn shutdown_exports_what_is_still_buffered() {
        let _exporters = EXPORTER_TESTS.lock().await;
        let paths: Arc<StdMutex<Vec<String>>> = Arc::default();
        let store = Arc::clone(&paths);
        let app = axum::Router::new().fallback(move |uri: axum::http::Uri| {
            store.lock().unwrap().push(uri.path().to_string());
            async { axum::http::StatusCode::OK }
        });
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let endpoint = format!("http://{}", listener.local_addr().unwrap());
        tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });

        let sink =
            SpanSink::otlp_http("svc".into(), &endpoint, Duration::from_secs(60)).expect("sink");
        crate::metrics::metrics().add(crate::metrics::OUTBOX_FAILED, 1, &[("context", "stop")]);
        sink.record_span(span("last request", SpanKind::Server, None));
        sink.clone().shutdown().await;

        let paths = paths.lock().unwrap();
        for path in ["/v1/traces", "/v1/metrics"] {
            assert!(paths.iter().any(|p| p == path), "{path}: {paths:?}");
        }
    }

    #[tokio::test]
    async fn otlp_exporter_posts_traces_logs_and_metrics() {
        use tracing_subscriber::layer::SubscriberExt;
        let _exporters = EXPORTER_TESTS.lock().await;
        {
            assert!(current_trace_parent().is_none());
            let tp = W3cTraceContext::generate_root().to_traceparent();
            let seen = with_trace_parent(Some(tp.clone()), async { current_trace_parent() }).await;
            assert_eq!(seen.as_deref(), Some(tp.as_str()));

            let sink = SpanSink::in_memory();
            let parent = W3cTraceContext::generate_root();
            let pending =
                PublishSpan::start(Some(&sink), &parent, "in-memory", "t", uuid::Uuid::nil(), 2);
            assert!(pending.traceparent.contains(&parent.trace_id));
            assert!(sink.recorded().is_empty());
            drop(pending);
            assert_eq!(
                sink.recorded()[0].status_error.as_deref(),
                Some("Publish cancelled")
            );

            assert!(SpanSink::otlp_http("svc".into(), "   ", Duration::from_secs(60)).is_none());
        }

        let received: Arc<StdMutex<Vec<(String, serde_json::Value)>>> = Arc::default();
        let store = Arc::clone(&received);
        let app = axum::Router::new().fallback(
            move |uri: axum::http::Uri, axum::Json(body): axum::Json<serde_json::Value>| {
                let store = Arc::clone(&store);
                async move {
                    store.lock().unwrap().push((uri.path().to_string(), body));
                    axum::http::StatusCode::OK
                }
            },
        );
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });

        let sink = SpanSink::otlp_http(
            "ModularMonolith.Test".into(),
            &format!("http://{addr}/v1/traces/"),
            Duration::from_millis(100),
        )
        .expect("exporter");
        crate::metrics::metrics().add(crate::metrics::OUTBOX_FAILED, 1, &[("context", "test")]);
        sink.record_span(span("GET /health", SpanKind::Server, None));
        assert!(sink.recorded().is_empty());

        let _guard =
            tracing::subscriber::set_default(tracing_subscriber::registry().with(OtlpLogLayer));
        let tp = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01".to_string();
        with_trace_parent(Some(tp), async {
            tracing::warn!(sku = "GPU-1", count = 3, "stock is low");
        })
        .await;
        for i in 0..64 {
            tracing::info!("bulk {i}");
        }

        let has = |path: &str| received.lock().unwrap().iter().any(|(p, _)| p == path);
        for _ in 0..100 {
            if has("/v1/traces") && has("/v1/logs") && has("/v1/metrics") {
                break;
            }
            tokio::time::sleep(Duration::from_millis(20)).await;
        }
        drop(sink);
        let bodies = received.lock().unwrap().clone();
        let logs: Vec<serde_json::Value> = bodies
            .iter()
            .filter(|(p, _)| p == "/v1/logs")
            .flat_map(|(_, b)| {
                b["resourceLogs"][0]["scopeLogs"][0]["logRecords"]
                    .as_array()
                    .cloned()
                    .unwrap_or_default()
            })
            .collect();
        let warn = logs
            .iter()
            .find(|l| l["body"]["stringValue"] == "stock is low")
            .expect("warn record exported");
        assert_eq!(warn["traceId"], "4bf92f3577b34da6a3ce929d0e0e4736");
        assert_eq!(warn["attributes"][0]["value"]["stringValue"], "GPU-1");
        assert_eq!(warn["attributes"][1]["value"]["stringValue"], "3");
        assert!(has("/v1/traces"), "spans exported");
        let metrics = bodies
            .iter()
            .find(|(p, _)| p == "/v1/metrics")
            .map(|(_, b)| b["resourceMetrics"][0]["scopeMetrics"][0]["metrics"].clone())
            .expect("metrics exported");
        assert!(metrics
            .as_array()
            .unwrap()
            .iter()
            .any(|m| m["name"] == crate::metrics::OUTBOX_FAILED));
        assert_eq!(
            bodies[0].1.as_object().unwrap().values().next().unwrap()[0]["resource"]["attributes"]
                [0]["value"]["stringValue"],
            "ModularMonolith.Test"
        );
    }
}
