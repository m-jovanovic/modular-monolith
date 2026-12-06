use crate::users::contracts::UserRegisteredIntegrationEvent;
use crate::users::database::UsersDb;
use crate::users::domain::Role;
use crate::users::domain::User;
use crate::users::domain::UserErrors;
use crate::users::domain::UserRegisteredDomainEvent;
use crate::users::features::get_user::GetUserHandler;
use crate::users::UsersModule;
use axum::extract::State;
use axum::http::header;
use axum::http::StatusCode;
use axum::response::IntoResponse;
use axum::response::Response;
use axum::Json;
use chrono::DateTime;
use chrono::Utc;
use modular_monolith_common_application::publish_integration_event;
use modular_monolith_common_application::DateTimeProvider;
use modular_monolith_common_application::EventBus;
use modular_monolith_common_application::Validator;
use modular_monolith_common_domain::AppResult;
use modular_monolith_common_infrastructure::hash_password;
use modular_monolith_common_presentation::api_problem;
use modular_monolith_common_presentation::ApiJson;
use serde::Deserialize;
use sqlx::PgPool;
use std::sync::Arc;
use uuid::Uuid;

#[derive(Debug, Clone)]
pub struct RegisterUserCommand {
    pub email: String,
    pub password: String,
    pub first_name: String,
    pub last_name: String,
    pub role_name: Option<String>,
}

pub struct RegisterUserHandler;

impl RegisterUserHandler {
    pub async fn handle(
        db: &UsersDb,
        clock: &dyn DateTimeProvider,
        cmd: RegisterUserCommand,
    ) -> AppResult<Uuid> {
        let mut v = Validator::new();
        v.not_empty(&cmd.email, "Email");
        v.email(&cmd.email, "Email");
        v.max_len(&cmd.email, 256, "Email");
        v.not_empty(&cmd.password, "Password");
        v.min_len(&cmd.password, 8, "Password");
        v.max_len(&cmd.password, 128, "Password");
        v.not_empty(&cmd.first_name, "FirstName");
        v.max_len(&cmd.first_name, 100, "FirstName");
        v.not_empty(&cmd.last_name, "LastName");
        v.max_len(&cmd.last_name, 100, "LastName");
        v.finish()?;

        let normalized_email = cmd.email.trim().to_ascii_lowercase();
        if db.exists_by_email(&normalized_email).await? {
            return Err(UserErrors::email_already_in_use());
        }

        let target_role = match cmd.role_name.as_deref().map(str::trim) {
            None | Some("") => Role::Customer,
            Some(role_str) => {
                Role::from_name(role_str).ok_or_else(|| UserErrors::invalid_role(role_str))?
            }
        };

        let password_hash = hash_password(&cmd.password);
        let mut user = User::create(
            &normalized_email,
            &cmd.first_name,
            &cmd.last_name,
            password_hash,
            target_role,
            clock.utc_now(),
        )?;
        let events = user.take_domain_events();
        db.insert(&user, &events).await?;
        Ok(user.id)
    }
}

pub struct UserRegisteredDomainEventHandler;

impl UserRegisteredDomainEventHandler {
    pub async fn handle(
        pool: &PgPool,
        event_bus: &dyn EventBus,
        event_id: Uuid,
        occurred_on_utc: DateTime<Utc>,
        ev: UserRegisteredDomainEvent,
    ) -> AppResult<()> {
        let user = GetUserHandler::handle(pool, ev.user_id).await?;
        publish_integration_event(
            event_bus,
            &UserRegisteredIntegrationEvent {
                id: event_id,
                occurred_on_utc,
                user_id: user.id,
                email: user.email,
                first_name: user.first_name,
                last_name: user.last_name,
            },
        )
        .await
    }
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct RegisterUserRequest {
    #[serde(default)]
    email: String,
    #[serde(default)]
    password: String,
    #[serde(default)]
    first_name: String,
    #[serde(default)]
    last_name: String,
}

pub(crate) async fn register_user(
    State(module): State<Arc<UsersModule>>,
    ApiJson(req): ApiJson<RegisterUserRequest>,
) -> Response {
    if module.is_oidc_mode() {
        return api_problem(UserErrors::local_auth_disabled_register());
    }
    match RegisterUserHandler::handle(
        &module.db,
        module.clock.as_ref(),
        RegisterUserCommand {
            email: req.email,
            password: req.password,
            first_name: req.first_name,
            last_name: req.last_name,
            role_name: None,
        },
    )
    .await
    {
        Ok(id) => (
            StatusCode::CREATED,
            [(header::LOCATION, format!("/api/users/{id}"))],
            Json(serde_json::json!({ "userId": id })),
        )
            .into_response(),
        Err(err) => api_problem(err),
    }
}
