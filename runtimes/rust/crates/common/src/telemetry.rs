//! W3C trace context propagation and span export (OTLP/HTTP JSON).

use std::future::Future;
use std::sync::{Arc, Mutex as StdMutex};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use rand::Rng;
use tokio::sync::mpsc;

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
        let mut rng = rand::rng();
        let mut trace_bytes = [0u8; 16];
        let mut span_bytes = [0u8; 8];
        rng.fill_bytes(&mut trace_bytes);
        rng.fill_bytes(&mut span_bytes);
        if trace_bytes.iter().all(|&b| b == 0) {
            trace_bytes[15] = 1;
        }
        if span_bytes.iter().all(|&b| b == 0) {
            span_bytes[7] = 1;
        }
        Self {
            trace_id: encode_hex_lower(&trace_bytes),
            span_id: encode_hex_lower(&span_bytes),
            flags: "01".to_string(),
        }
    }

    pub fn parse_traceparent(raw: &str) -> Option<Self> {
        let trimmed = raw.trim();
        let parts: Vec<&str> = trimmed.split('-').collect();
        if parts.len() != 4 {
            return None;
        }
        if parts[0].len() != 2 || !parts[0].chars().all(|c| c.is_ascii_hexdigit()) {
            return None;
        }
        if parts[1].len() != 32
            || !parts[1].chars().all(|c| c.is_ascii_hexdigit())
            || parts[1].chars().all(|c| c == '0')
        {
            return None;
        }
        if parts[2].len() != 16
            || !parts[2].chars().all(|c| c.is_ascii_hexdigit())
            || parts[2].chars().all(|c| c == '0')
        {
            return None;
        }
        if parts[3].len() != 2 || !parts[3].chars().all(|c| c.is_ascii_hexdigit()) {
            return None;
        }
        Some(Self {
            trace_id: parts[1].to_ascii_lowercase(),
            span_id: parts[2].to_ascii_lowercase(),
            flags: parts[3].to_ascii_lowercase(),
        })
    }

    pub fn child_span(&self) -> (Self, String) {
        let mut rng = rand::rng();
        let mut span_bytes = [0u8; 8];
        rng.fill_bytes(&mut span_bytes);
        if span_bytes.iter().all(|&b| b == 0) {
            span_bytes[7] = 1;
        }
        let parent_span_id = self.span_id.clone();
        let child = Self {
            trace_id: self.trace_id.clone(),
            span_id: encode_hex_lower(&span_bytes),
            flags: self.flags.clone(),
        };
        (child, parent_span_id)
    }

    pub fn to_traceparent(&self) -> String {
        format!("00-{}-{}-{}", self.trace_id, self.span_id, self.flags)
    }
}

fn encode_hex_lower(bytes: &[u8]) -> String {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let mut out = String::with_capacity(bytes.len() * 2);
    for &b in bytes {
        out.push(HEX[(b >> 4) as usize] as char);
        out.push(HEX[(b & 0x0f) as usize] as char);
    }
    out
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
    Otlp(mpsc::Sender<RecordedSpan>),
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
            SinkTarget::Otlp(sender) => {
                let _ = sender.try_send(span);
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
            SinkTarget::Otlp(_) => Vec::new(),
        }
    }

    /// Batches spans to `<endpoint>/v1/traces` as OTLP JSON on a background task.
    pub fn otlp_http(service_name: String, raw_endpoint: &str) -> Option<Self> {
        let trimmed = raw_endpoint.trim();
        if trimmed.is_empty() {
            return None;
        }
        let traces_url = if trimmed.ends_with("/v1/traces") {
            trimmed.to_string()
        } else {
            format!("{}/v1/traces", trimmed.trim_end_matches('/'))
        };

        let (sender, mut receiver) = mpsc::channel::<RecordedSpan>(2048);
        let client = reqwest::Client::builder()
            .timeout(Duration::from_secs(3))
            .build()
            .ok()?;

        tokio::spawn(async move {
            let mut batch: Vec<RecordedSpan> = Vec::with_capacity(64);
            loop {
                let first = receiver.recv().await;
                let Some(span) = first else {
                    break;
                };
                batch.push(span);
                while batch.len() < 64 {
                    match receiver.try_recv() {
                        Ok(next_span) => batch.push(next_span),
                        Err(_) => break,
                    }
                }
                let payload = build_otlp_json_payload(&service_name, &batch);
                batch.clear();
                let _ = client.post(&traces_url).json(&payload).send().await;
            }
        });

        Some(Self {
            target: Arc::new(SinkTarget::Otlp(sender)),
        })
    }
}

fn build_otlp_json_payload(service_name: &str, spans: &[RecordedSpan]) -> serde_json::Value {
    let otlp_spans: Vec<serde_json::Value> = spans
        .iter()
        .map(|s| {
            let attrs: Vec<serde_json::Value> = s
                .attributes
                .iter()
                .map(|(k, v)| {
                    serde_json::json!({
                        "key": k,
                        "value": { "stringValue": v }
                    })
                })
                .collect();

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
                "attributes": attrs,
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
            "resource": {
                "attributes": [{
                    "key": "service.name",
                    "value": { "stringValue": service_name }
                }]
            },
            "scopeSpans": [{
                "scope": { "name": "ModularMonolith.Rust" },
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

/// Records a producer span for a publish and returns the traceparent subscribers continue from.
pub fn record_publish_span(
    sink: Option<&SpanSink>,
    parent: &W3cTraceContext,
    transport: &str,
    topic: &str,
    event_id: uuid::Uuid,
    subscriber_count: usize,
) -> String {
    let (ctx, parent_span_id) = parent.child_span();
    let traceparent = ctx.to_traceparent();
    if let Some(sink) = sink {
        let now = unix_time_nanos();
        sink.record_span(RecordedSpan {
            trace_id: ctx.trace_id,
            span_id: ctx.span_id,
            parent_span_id: Some(parent_span_id),
            name: format!("publish {topic}"),
            kind: SpanKind::Producer,
            start_time_unix_nano: now,
            end_time_unix_nano: now,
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
        });
    }
    traceparent
}

#[cfg(test)]
mod tests {
    use super::*;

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

    #[tokio::test]
    async fn task_local_trace_parent_sinks_and_otlp_payload_work() {
        assert!(current_trace_parent().is_none());
        let tp = W3cTraceContext::generate_root().to_traceparent();
        let seen = with_trace_parent(Some(tp.clone()), async { current_trace_parent() }).await;
        assert_eq!(seen.as_deref(), Some(tp.as_str()));
        assert!(unix_time_nanos() > 0);

        let sink = SpanSink::in_memory();
        let parent = W3cTraceContext::generate_root();
        let child =
            record_publish_span(Some(&sink), &parent, "in-memory", "t", uuid::Uuid::nil(), 2);
        assert!(child.contains(&parent.trace_id));
        assert_eq!(sink.recorded()[0].kind, SpanKind::Producer);

        assert!(SpanSink::otlp_http("svc".into(), "   ").is_none());
        let exporter = SpanSink::otlp_http("svc".into(), "http://127.0.0.1:9").expect("exporter");
        exporter.record_span(span("dropped", SpanKind::Internal, None));
        assert!(exporter.recorded().is_empty());

        let payload = build_otlp_json_payload(
            "ModularMonolith.Test",
            &[
                span("GET /health", SpanKind::Server, None),
                span("err", SpanKind::Internal, Some("boom")),
            ],
        );
        let spans = payload["resourceSpans"][0]["scopeSpans"][0]["spans"]
            .as_array()
            .unwrap();
        assert_eq!(spans.len(), 2);
    }
}
