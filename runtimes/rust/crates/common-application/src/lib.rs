use std::future::Future;

use async_trait::async_trait;
use chrono::{DateTime, Utc};
use modular_monolith_common_domain::{iso_utc, AppError, AppResult, ErrorType, ValidationIssue};
use rand::Rng;
use serde::{de::DeserializeOwned, Deserialize, Serialize};
use uuid::Uuid;

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PagedList<T> {
    pub items: Vec<T>,
    pub page: i32,
    pub page_size: i32,
    pub total_count: i32,
    pub has_next_page: bool,
    pub has_previous_page: bool,
}

impl<T> PagedList<T> {
    pub fn new(items: Vec<T>, page: i32, page_size: i32, total_count: i32) -> Self {
        let has_next_page = (page as i64) * (page_size as i64) < (total_count as i64);
        let has_previous_page = page > 1;
        Self {
            items,
            page,
            page_size,
            total_count,
            has_next_page,
            has_previous_page,
        }
    }
}

pub trait IntegrationEvent: Serialize + DeserializeOwned + Send + Sync + 'static {
    const EVENT_TYPE_NAME: &'static str;

    fn event_id(&self) -> Uuid;
    fn occurred_on_utc(&self) -> DateTime<Utc>;
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RawIntegrationEvent {
    pub id: Uuid,
    pub event_type_name: String,
    pub topic_name: String,
    pub occurred_on_utc: DateTime<Utc>,
    pub payload: serde_json::Value,
    pub trace_parent: Option<String>,
}

pub fn build_topic_name(event_type_name: &str) -> String {
    let suffix = "IntegrationEvent";
    let raw = if event_type_name.ends_with(suffix) && event_type_name.len() > suffix.len() {
        &event_type_name[..event_type_name.len() - suffix.len()]
    } else {
        event_type_name
    };

    let mut out = String::with_capacity(raw.len() + 8);
    for (idx, ch) in raw.chars().enumerate() {
        if idx > 0 && ch.is_ascii_uppercase() {
            out.push('-');
            out.push(ch.to_ascii_lowercase());
        } else {
            out.push(ch.to_ascii_lowercase());
        }
    }
    out
}

#[async_trait]
pub trait EventBus: Send + Sync {
    async fn publish_raw(&self, event: RawIntegrationEvent) -> AppResult<()>;
}

pub async fn publish_integration_event<E: IntegrationEvent>(
    bus: &dyn EventBus,
    event: &E,
) -> AppResult<()> {
    let payload = serde_json::to_value(event)
        .map_err(|e| AppError::failure("EventBus.Serialize", e.to_string()))?;
    let raw = RawIntegrationEvent {
        id: event.event_id(),
        event_type_name: E::EVENT_TYPE_NAME.to_string(),
        topic_name: build_topic_name(E::EVENT_TYPE_NAME),
        occurred_on_utc: event.occurred_on_utc(),
        payload,
        trace_parent: current_trace_parent(),
    };
    bus.publish_raw(raw).await
}

#[async_trait]
pub trait RawIntegrationEventHandler: Send + Sync {
    async fn handle_raw(&self, event: &RawIntegrationEvent) -> Result<(), String>;
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct TopicSubscriptionTelemetry {
    pub topic_name: String,
    pub event_type_name: String,
    pub subscription_name: String,
    pub handler_type_name: String,
    pub pending_messages: usize,
    pub delivered_count: u64,
    pub retried_count: u64,
    pub dead_lettered_count: u64,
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

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct EventBusDiagnosticsSnapshot {
    pub total_published: u64,
    pub total_delivered: u64,
    pub total_retried: u64,
    pub total_dead_lettered: u64,
    pub active_in_flight: usize,
    pub subscriptions: Vec<TopicSubscriptionTelemetry>,
    pub dead_letters: Vec<DeadLetterItem>,
}

#[async_trait]
pub trait EventBusDiagnostics: Send + Sync {
    fn get_snapshot(&self) -> EventBusDiagnosticsSnapshot;
    async fn replay_dead_letter(&self, dead_letter_id: Uuid) -> bool;
    async fn wait_for_idle(&self, timeout: std::time::Duration) -> bool;
}

pub trait DateTimeProvider: Send + Sync {
    fn utc_now(&self) -> DateTime<Utc>;
}

#[async_trait]
pub trait CacheService: Send + Sync {
    async fn get_json(&self, key: &str) -> Option<serde_json::Value>;
    async fn set_json(&self, key: &str, value: serde_json::Value, ttl: std::time::Duration);
    async fn remove(&self, key: &str);
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PermissionsResponse {
    pub user_id: Uuid,
    pub permissions: Vec<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ExternalIdentityInfo {
    pub identity_id: String,
    pub email: String,
    pub first_name: String,
    pub last_name: String,
}

#[async_trait]
pub trait PermissionService: Send + Sync {
    async fn get_user_permissions(&self, identity_id: &str) -> AppResult<PermissionsResponse>;
    async fn get_or_provision_external_user(
        &self,
        external_identity: ExternalIdentityInfo,
    ) -> AppResult<PermissionsResponse>;
}

#[async_trait]
pub trait SpanSink: Send + Sync {
    fn record_span(&self, span: RecordedSpan);
}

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

#[derive(Default)]
pub struct Validator {
    issues: Vec<ValidationIssue>,
}

impl Validator {
    pub fn new() -> Self {
        Self { issues: Vec::new() }
    }

    pub fn check(&mut self, condition: bool, code: &str, description: &str) {
        if !condition {
            self.issues.push(ValidationIssue {
                code: code.to_string(),
                description: description.to_string(),
                error_type: ErrorType::Validation,
            });
        }
    }

    pub fn not_empty(&mut self, value: &str, field: &str) {
        self.check(
            !value.trim().is_empty(),
            &format!("{field}.NotEmpty"),
            &format!("'{field}' must not be empty."),
        );
    }

    pub fn max_len(&mut self, value: &str, max: usize, field: &str) {
        self.check(
            value.chars().count() <= max,
            &format!("{field}.MaxLength"),
            &format!("'{field}' must be at most {max} characters."),
        );
    }

    pub fn min_len(&mut self, value: &str, min: usize, field: &str) {
        self.check(
            value.chars().count() >= min,
            &format!("{field}.MinLength"),
            &format!("'{field}' must be at least {min} characters."),
        );
    }

    pub fn not_nil_uuid(&mut self, id: Uuid, field: &str) {
        self.check(
            !id.is_nil(),
            &format!("{field}.NotEmpty"),
            &format!("'{field}' must not be empty."),
        );
    }

    pub fn email(&mut self, value: &str, field: &str) {
        let trimmed = value.trim();
        let valid = match trimmed.split_once('@') {
            Some((local, domain)) => {
                !local.is_empty() && !domain.is_empty() && !trimmed.contains(char::is_whitespace)
            }
            None => false,
        };
        self.check(
            valid,
            &format!("{field}.InvalidEmail"),
            &format!("'{field}' is not a valid email address."),
        );
    }

    pub fn finish(self) -> AppResult<()> {
        if self.issues.is_empty() {
            Ok(())
        } else {
            Err(AppError::validation(self.issues))
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn build_topic_name_converts_pascal_case_and_strips_suffix() {
        assert_eq!(
            build_topic_name("UserRegisteredIntegrationEvent"),
            "user-registered"
        );
        assert_eq!(
            build_topic_name("OrderStockReservedIntegrationEvent"),
            "order-stock-reserved"
        );
        assert_eq!(
            build_topic_name("ProductPublishedIntegrationEvent"),
            "product-published"
        );
        assert_eq!(
            build_topic_name("ShipmentDispatchedIntegrationEvent"),
            "shipment-dispatched"
        );
    }

    #[test]
    fn w3c_traceparent_roundtrips_and_creates_child() {
        let root = W3cTraceContext::generate_root();
        let header = root.to_traceparent();
        let parsed = W3cTraceContext::parse_traceparent(&header).expect("valid traceparent");
        assert_eq!(parsed.trace_id, root.trace_id);
        let (child, parent_span) = parsed.child_span();
        assert_eq!(parent_span, root.span_id);
        assert_eq!(child.trace_id, root.trace_id);
        assert_ne!(child.span_id, root.span_id);

        // Invalid traceparent forms
        assert!(W3cTraceContext::parse_traceparent("invalid").is_none());
        assert!(W3cTraceContext::parse_traceparent(
            "0-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"
        )
        .is_none());
        assert!(W3cTraceContext::parse_traceparent(
            "00-00000000000000000000000000000000-00f067aa0ba902b7-01"
        )
        .is_none());
        assert!(W3cTraceContext::parse_traceparent(
            "00-4bf92f3577b34da6a3ce929d0e0e4736-0000000000000000-01"
        )
        .is_none());
        assert!(W3cTraceContext::parse_traceparent(
            "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-zz"
        )
        .is_none());
    }

    #[test]
    fn paged_list_and_topic_name_and_validator_cover_all_branches() {
        let p1 = PagedList::new(vec![1, 2], 1, 2, 5);
        assert!(p1.has_next_page);
        assert!(!p1.has_previous_page);

        let p3 = PagedList::new(vec![5], 3, 2, 5);
        assert!(!p3.has_next_page);
        assert!(p3.has_previous_page);

        assert_eq!(build_topic_name("CustomEvent"), "custom-event");
        assert_eq!(build_topic_name("IntegrationEvent"), "integration-event");

        let mut ok_v = Validator::default();
        ok_v.not_empty("hello", "Name");
        ok_v.min_len("password", 8, "Password");
        ok_v.max_len("abc", 5, "Code");
        ok_v.not_nil_uuid(Uuid::new_v4(), "Id");
        ok_v.email("user@example.com", "Email");
        assert!(ok_v.finish().is_ok());

        let mut bad_v = Validator::new();
        bad_v.not_empty("   ", "Name");
        bad_v.min_len("short", 8, "Password");
        bad_v.max_len("toolong", 3, "Code");
        bad_v.not_nil_uuid(Uuid::nil(), "Id");
        bad_v.email("missing-at", "Email1");
        bad_v.email("bad @example.com", "Email2");
        let err = bad_v.finish().expect_err("validation fails");
        assert_eq!(err.error_type, ErrorType::Validation);
        assert_eq!(err.validation_errors.len(), 6);
    }

    #[tokio::test]
    async fn publish_integration_event_propagates_task_local_trace_parent() {
        use std::sync::Mutex;

        #[derive(Serialize, Deserialize)]
        struct TestEvt {
            id: Uuid,
            occurred_on_utc: DateTime<Utc>,
        }
        impl IntegrationEvent for TestEvt {
            const EVENT_TYPE_NAME: &'static str = "TestEvtIntegrationEvent";
            fn event_id(&self) -> Uuid {
                self.id
            }
            fn occurred_on_utc(&self) -> DateTime<Utc> {
                self.occurred_on_utc
            }
        }

        struct RecordingBus(Mutex<Vec<RawIntegrationEvent>>);
        #[async_trait]
        impl EventBus for RecordingBus {
            async fn publish_raw(&self, event: RawIntegrationEvent) -> AppResult<()> {
                self.0.lock().unwrap().push(event);
                Ok(())
            }
        }

        assert!(current_trace_parent().is_none());
        let bus = RecordingBus(Mutex::new(Vec::new()));
        let tp = W3cTraceContext::generate_root().to_traceparent();
        with_trace_parent(Some(tp.clone()), async {
            assert_eq!(current_trace_parent().as_deref(), Some(tp.as_str()));
            publish_integration_event(
                &bus,
                &TestEvt {
                    id: Uuid::new_v4(),
                    occurred_on_utc: Utc::now(),
                },
            )
            .await
            .expect("published");
        })
        .await;

        let captured = bus.0.lock().unwrap();
        assert_eq!(captured.len(), 1);
        assert_eq!(captured[0].topic_name, "test-evt");
        assert_eq!(captured[0].trace_parent.as_deref(), Some(tp.as_str()));
    }
}
