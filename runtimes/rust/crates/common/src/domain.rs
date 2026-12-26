use chrono::{DateTime, Utc};
use serde::Serialize;
use uuid::Uuid;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
pub enum ErrorType {
    Failure = 0,
    Validation = 1,
    Problem = 2,
    NotFound = 3,
    Conflict = 4,
}

impl Serialize for ErrorType {
    fn serialize<S>(&self, serializer: S) -> Result<S::Ok, S::Error>
    where
        S: serde::Serializer,
    {
        serializer.serialize_u8(*self as u8)
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ValidationIssue {
    pub code: String,
    pub description: String,
    #[serde(rename = "type")]
    pub error_type: ErrorType,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AppError {
    pub code: String,
    pub description: String,
    pub error_type: ErrorType,
    pub validation_errors: Vec<ValidationIssue>,
}

impl AppError {
    fn new(error_type: ErrorType, code: impl Into<String>, description: impl Into<String>) -> Self {
        Self {
            code: code.into(),
            description: description.into(),
            error_type,
            validation_errors: Vec::new(),
        }
    }

    pub fn failure(code: impl Into<String>, description: impl Into<String>) -> Self {
        Self::new(ErrorType::Failure, code, description)
    }

    pub fn problem(code: impl Into<String>, description: impl Into<String>) -> Self {
        Self::new(ErrorType::Problem, code, description)
    }

    pub fn not_found(code: impl Into<String>, description: impl Into<String>) -> Self {
        Self::new(ErrorType::NotFound, code, description)
    }

    pub fn conflict(code: impl Into<String>, description: impl Into<String>) -> Self {
        Self::new(ErrorType::Conflict, code, description)
    }

    pub fn validation(issues: Vec<ValidationIssue>) -> Self {
        Self {
            code: "General.Validation".to_string(),
            description: "One or more validation errors occurred.".to_string(),
            error_type: ErrorType::Validation,
            validation_errors: issues,
        }
    }

    pub fn single_validation(code: impl Into<String>, description: impl Into<String>) -> Self {
        Self::validation(vec![ValidationIssue {
            code: code.into(),
            description: description.into(),
            error_type: ErrorType::Validation,
        }])
    }
}

impl std::fmt::Display for AppError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "{}: {}", self.code, self.description)
    }
}

impl std::error::Error for AppError {}

pub type AppResult<T> = Result<T, AppError>;

#[derive(Debug, Clone)]
pub struct DomainEventEnvelope {
    pub id: Uuid,
    pub event_type: String,
    pub content: serde_json::Value,
    pub occurred_on_utc: DateTime<Utc>,
}

impl DomainEventEnvelope {
    pub fn new<T: Serialize>(
        event_type: &str,
        occurred_on_utc: DateTime<Utc>,
        payload: &T,
    ) -> Self {
        let id = Uuid::now_v7();
        let mut content = serde_json::to_value(payload).expect("a domain event serializes");
        let fields = content.as_object_mut().expect("a domain event is a struct");
        fields.insert("id".to_string(), serde_json::json!(id));
        fields.insert(
            "occurredOnUtc".to_string(),
            serde_json::json!(occurred_on_utc),
        );
        Self {
            id,
            event_type: event_type.to_string(),
            content,
            occurred_on_utc,
        }
    }
}

pub mod iso_utc {
    use chrono::{DateTime, Utc};
    use serde::{self, Deserialize, Deserializer, Serializer};

    pub fn serialize<S>(date: &DateTime<Utc>, serializer: S) -> Result<S::Ok, S::Error>
    where
        S: Serializer,
    {
        serializer.serialize_str(&date.to_rfc3339_opts(chrono::SecondsFormat::Micros, true))
    }

    pub fn deserialize<'de, D>(deserializer: D) -> Result<DateTime<Utc>, D::Error>
    where
        D: Deserializer<'de>,
    {
        DateTime::<Utc>::deserialize(deserializer)
    }
}

pub mod iso_utc_opt {
    use chrono::{DateTime, Utc};
    use serde::{self, Deserialize, Deserializer, Serializer};

    pub fn serialize<S>(date: &Option<DateTime<Utc>>, serializer: S) -> Result<S::Ok, S::Error>
    where
        S: Serializer,
    {
        match date {
            Some(dt) => {
                serializer.serialize_some(&dt.to_rfc3339_opts(chrono::SecondsFormat::Micros, true))
            }
            None => serializer.serialize_none(),
        }
    }

    pub fn deserialize<'de, D>(deserializer: D) -> Result<Option<DateTime<Utc>>, D::Error>
    where
        D: Deserializer<'de>,
    {
        Option::<DateTime<Utc>>::deserialize(deserializer)
    }
}

#[cfg(test)]
mod tests {
    use chrono::TimeZone;

    use super::*;

    #[derive(Serialize)]
    struct TimestampHolder {
        #[serde(with = "iso_utc")]
        required: DateTime<Utc>,
        #[serde(with = "iso_utc_opt")]
        optional: Option<DateTime<Utc>>,
    }

    fn timestamp() -> DateTime<Utc> {
        Utc.with_ymd_and_hms(2026, 12, 3, 10, 20, 30).unwrap()
            + chrono::Duration::microseconds(123_456)
    }

    #[test]
    fn error_type_serializes_as_its_number() {
        let cases = [
            (ErrorType::Failure, 0u8),
            (ErrorType::Validation, 1),
            (ErrorType::Problem, 2),
            (ErrorType::NotFound, 3),
            (ErrorType::Conflict, 4),
        ];
        for (variant, expected_num) in cases {
            let json = serde_json::to_string(&variant).expect("serialize");
            assert_eq!(json, expected_num.to_string());
        }
        let fallback: ErrorType = serde_json::from_str("99").expect("unknown maps to failure");
        assert_eq!(fallback, ErrorType::Failure);
        assert_eq!(
            AppError::failure("Sys.Fail", "boom").to_string(),
            "Sys.Fail: boom"
        );
        let problem = AppError::problem("Dom.Problem", "invalid state");
        assert_eq!(problem.error_type, ErrorType::Problem);
        let validation = AppError::single_validation("Field.Req", "Field is required.");
        assert_eq!(validation.code, "General.Validation");
        assert_eq!(validation.validation_errors.len(), 1);
        assert_eq!(validation.validation_errors[0].code, "Field.Req");
    }

    #[test]
    fn domain_event_envelope_stamps_metadata() {
        let ts = timestamp();
        let env =
            DomainEventEnvelope::new("SampleEvent", ts, &serde_json::json!({ "sku": "SRV-1" }));
        assert_eq!(env.event_type, "SampleEvent");
        assert_eq!(
            env.content["id"].as_str(),
            Some(env.id.to_string().as_str())
        );
        assert!(env.content["occurredOnUtc"].is_string());
    }

    #[test]
    fn timestamps_are_written_in_utc_with_microseconds() {
        let ts = timestamp();
        let json = |optional| {
            serde_json::to_string(&TimestampHolder {
                required: ts,
                optional,
            })
            .expect("timestamps serialize")
        };
        assert_eq!(
            json(Some(ts)),
            r#"{"required":"2026-12-03T10:20:30.123456Z","optional":"2026-12-03T10:20:30.123456Z"}"#
        );
        assert_eq!(
            json(None),
            r#"{"required":"2026-12-03T10:20:30.123456Z","optional":null}"#
        );
    }
}
