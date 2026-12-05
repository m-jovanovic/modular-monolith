use std::collections::HashSet;

use axum::body::Bytes;
use axum::extract::{FromRequest, Path, Request};
use axum::http::{header, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::Json;
use modular_monolith_common_domain::{AppError, ErrorType, ValidationIssue};
use serde::de::DeserializeOwned;
use serde::Serialize;
use uuid::Uuid;

#[derive(Debug, Clone)]
pub enum AuthOutcome {
    Anonymous,
    InvalidToken,
    Authenticated(AuthenticatedPrincipal),
}

#[derive(Debug, Clone)]
pub struct AuthenticatedPrincipal {
    pub user_id: Uuid,
    pub identity_id: String,
    pub email: Option<String>,
    pub permissions: HashSet<String>,
}

impl AuthenticatedPrincipal {
    pub fn has_permission(&self, perm: &str) -> bool {
        self.permissions.contains(perm)
    }
}

pub fn require_authenticated(
    outcome: Option<&AuthOutcome>,
) -> Result<&AuthenticatedPrincipal, Response> {
    match outcome {
        Some(AuthOutcome::Authenticated(principal)) => Ok(principal),
        _ => Err(StatusCode::UNAUTHORIZED.into_response()),
    }
}

pub fn require_permission<'a>(
    outcome: Option<&'a AuthOutcome>,
    permission: &str,
) -> Result<&'a AuthenticatedPrincipal, Response> {
    let principal = require_authenticated(outcome)?;
    if !principal.has_permission(permission) {
        return Err(StatusCode::FORBIDDEN.into_response());
    }
    Ok(principal)
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ProblemDetailsPayload {
    #[serde(rename = "type")]
    pub problem_type: &'static str,
    pub title: String,
    pub status: u16,
    pub detail: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub errors: Option<Vec<ValidationIssue>>,
}

pub fn api_problem(error: AppError) -> Response {
    let (status, problem_type, title, detail, errors) = match error.error_type {
        ErrorType::Validation => (
            StatusCode::BAD_REQUEST,
            "https://tools.ietf.org/html/rfc7231#section-6.5.1",
            error.code,
            error.description,
            Some(error.validation_errors),
        ),
        ErrorType::Problem => (
            StatusCode::BAD_REQUEST,
            "https://tools.ietf.org/html/rfc7231#section-6.5.1",
            error.code,
            error.description,
            None,
        ),
        ErrorType::NotFound => (
            StatusCode::NOT_FOUND,
            "https://tools.ietf.org/html/rfc7231#section-6.5.4",
            error.code,
            error.description,
            None,
        ),
        ErrorType::Conflict => (
            StatusCode::CONFLICT,
            "https://tools.ietf.org/html/rfc7231#section-6.5.8",
            error.code,
            error.description,
            None,
        ),
        ErrorType::Failure => (
            StatusCode::INTERNAL_SERVER_ERROR,
            "https://tools.ietf.org/html/rfc7231#section-6.6.1",
            "Server failure".to_string(),
            "An unexpected error occurred.".to_string(),
            None,
        ),
    };

    let payload = ProblemDetailsPayload {
        problem_type,
        title,
        status: status.as_u16(),
        detail,
        errors,
    };

    (
        status,
        [(header::CONTENT_TYPE, "application/problem+json")],
        Json(payload),
    )
        .into_response()
}

pub struct ApiJson<T>(pub T);

impl<S, T> FromRequest<S> for ApiJson<T>
where
    S: Send + Sync,
    T: DeserializeOwned,
{
    type Rejection = Response;

    async fn from_request(req: Request, state: &S) -> Result<Self, Self::Rejection> {
        let bytes = Bytes::from_request(req, state)
            .await
            .map_err(|e| api_problem(AppError::single_validation("Request.Body", e.to_string())))?;

        serde_json::from_slice::<T>(&bytes)
            .map(ApiJson)
            .map_err(|e| {
                api_problem(AppError::single_validation(
                    "Request.InvalidJson",
                    format!("Invalid JSON payload: {e}"),
                ))
            })
    }
}

pub struct OptionalJson<T>(pub Option<T>);

impl<S, T> FromRequest<S> for OptionalJson<T>
where
    S: Send + Sync,
    T: DeserializeOwned,
{
    type Rejection = Response;

    async fn from_request(req: Request, state: &S) -> Result<Self, Self::Rejection> {
        let bytes = Bytes::from_request(req, state)
            .await
            .map_err(|e| api_problem(AppError::single_validation("Request.Body", e.to_string())))?;

        if bytes.is_empty() || bytes.iter().all(|b| b.is_ascii_whitespace()) {
            return Ok(OptionalJson(None));
        }

        if bytes.as_ref() == b"null" {
            return Ok(OptionalJson(None));
        }

        serde_json::from_slice::<T>(&bytes)
            .map(|v| OptionalJson(Some(v)))
            .map_err(|e| {
                api_problem(AppError::single_validation(
                    "Request.InvalidJson",
                    format!("Invalid JSON payload: {e}"),
                ))
            })
    }
}

pub fn parse_uuid_param(raw: &str, name: &str) -> Result<Uuid, Response> {
    Uuid::parse_str(raw).map_err(|_| {
        api_problem(AppError::not_found(
            "Route.InvalidId",
            format!("Identifier '{raw}' for '{name}' is not a valid UUID."),
        ))
    })
}

pub type RawIdPath = Path<String>;

#[cfg(test)]
mod tests {
    use axum::body::Body;
    use serde::Deserialize;

    use super::*;

    #[derive(Debug, Deserialize, PartialEq)]
    struct SampleBody {
        name: String,
    }

    #[test]
    fn auth_guards_and_problem_details_and_uuid_parser_cover_all_branches() {
        let mut perms = HashSet::new();
        perms.insert("orders:read".to_string());
        let principal = AuthenticatedPrincipal {
            user_id: Uuid::new_v4(),
            identity_id: "id-1".into(),
            email: Some("a@b.io".into()),
            permissions: perms,
        };
        assert!(principal.has_permission("orders:read"));
        assert!(!principal.has_permission("orders:manage"));

        assert_eq!(
            require_authenticated(None).unwrap_err().status(),
            StatusCode::UNAUTHORIZED
        );
        assert_eq!(
            require_authenticated(Some(&AuthOutcome::Anonymous))
                .unwrap_err()
                .status(),
            StatusCode::UNAUTHORIZED
        );
        assert_eq!(
            require_authenticated(Some(&AuthOutcome::InvalidToken))
                .unwrap_err()
                .status(),
            StatusCode::UNAUTHORIZED
        );

        let authed = AuthOutcome::Authenticated(principal);
        assert!(require_permission(Some(&authed), "orders:read").is_ok());
        assert_eq!(
            require_permission(Some(&authed), "orders:manage")
                .unwrap_err()
                .status(),
            StatusCode::FORBIDDEN
        );

        assert_eq!(
            api_problem(AppError::single_validation("F", "bad")).status(),
            StatusCode::BAD_REQUEST
        );
        assert_eq!(
            api_problem(AppError::problem("P", "bad")).status(),
            StatusCode::BAD_REQUEST
        );
        assert_eq!(
            api_problem(AppError::not_found("NF", "missing")).status(),
            StatusCode::NOT_FOUND
        );
        assert_eq!(
            api_problem(AppError::conflict("CF", "dup")).status(),
            StatusCode::CONFLICT
        );
        assert_eq!(
            api_problem(AppError::failure("FL", "err")).status(),
            StatusCode::INTERNAL_SERVER_ERROR
        );

        let valid_id = Uuid::new_v4();
        assert_eq!(
            parse_uuid_param(&valid_id.to_string(), "id").unwrap(),
            valid_id
        );
        assert_eq!(
            parse_uuid_param("not-a-uuid", "id").unwrap_err().status(),
            StatusCode::NOT_FOUND
        );
    }

    #[tokio::test]
    async fn api_json_and_optional_json_extractors_handle_valid_empty_null_and_invalid() {
        let req_ok = Request::builder()
            .body(Body::from(r#"{"name":"modular_monolith"}"#))
            .unwrap();
        let ApiJson(parsed) = ApiJson::<SampleBody>::from_request(req_ok, &())
            .await
            .expect("valid json");
        assert_eq!(parsed.name, "modular_monolith");

        let req_bad = Request::builder().body(Body::from("{bad")).unwrap();
        let err_resp = ApiJson::<SampleBody>::from_request(req_bad, &())
            .await
            .err()
            .expect("invalid json");
        assert_eq!(err_resp.status(), StatusCode::BAD_REQUEST);

        let opt_empty = Request::builder().body(Body::from("   ")).unwrap();
        let OptionalJson(none_empty) = OptionalJson::<SampleBody>::from_request(opt_empty, &())
            .await
            .expect("empty optional");
        assert!(none_empty.is_none());

        let opt_null = Request::builder().body(Body::from("null")).unwrap();
        let OptionalJson(none_null) = OptionalJson::<SampleBody>::from_request(opt_null, &())
            .await
            .expect("null optional");
        assert!(none_null.is_none());

        let opt_some = Request::builder()
            .body(Body::from(r#"{"name":"x"}"#))
            .unwrap();
        let OptionalJson(some_val) = OptionalJson::<SampleBody>::from_request(opt_some, &())
            .await
            .expect("some optional");
        assert_eq!(some_val, Some(SampleBody { name: "x".into() }));

        let opt_bad = Request::builder().body(Body::from("{invalid")).unwrap();
        let opt_err = OptionalJson::<SampleBody>::from_request(opt_bad, &())
            .await
            .err()
            .expect("bad optional");
        assert_eq!(opt_err.status(), StatusCode::BAD_REQUEST);
    }
}
