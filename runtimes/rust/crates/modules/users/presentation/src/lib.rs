mod authentication;
mod users;

use std::sync::Arc;

use axum::routing::{get, post, put};
use axum::Router;
use orbit_users_application::UsersModuleApi;

pub fn users_router(api: Arc<UsersModuleApi>) -> Router {
    Router::new()
        .route("/api/users/register", post(authentication::register_user))
        .route("/api/users/login", post(authentication::login_user))
        .route("/api/users/me", get(users::get_current_user))
        .route("/api/users", get(users::get_users))
        .route("/api/users/me/profile", put(users::update_profile))
        .route("/api/users/{id}/role", put(users::change_role))
        .with_state(api)
}
