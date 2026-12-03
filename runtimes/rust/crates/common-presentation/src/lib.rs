use std::collections::HashSet;

use axum::body::Bytes;
use axum::extract::{FromRequest, Path, Request};
use axum::http::{header, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::Json;
use orbit_common_domain::{AppError, ErrorType, ValidationIssue};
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

pub fn require_authenticated(outcome: Option<&AuthOutcome>) -> Result<&AuthenticatedPrincipal, Response> {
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

        serde_json::from_slice::<T>(&bytes).map(ApiJson).map_err(|e| {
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
