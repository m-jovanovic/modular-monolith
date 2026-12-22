//! A new installation without demo data gets its first administrator from the configuration.

use std::io::Write;
use std::sync::{Arc, Mutex};

use axum::http::StatusCode;
use chrono::Utc;
use modular_monolith_api::{build_app, ModularMonolithApp};
use modular_monolith_common::auth::JwtClaims;
use reqwest::Client;
use serde_json::{json, Value};
use uuid::Uuid;

use super::{
    default_test_config, login, reset_all_schemas, spawn_http_server, spawn_mock_oidc_idp,
    test_db_url, DB_TEST_LOCK,
};

const EMAIL: &str = "owner@example.com";
const PASSWORD: &str = "Owner!Passw0rd";

#[derive(Clone, Default)]
struct Logs(Arc<Mutex<Vec<u8>>>);

impl Write for Logs {
    fn write(&mut self, buf: &[u8]) -> std::io::Result<usize> {
        self.0.lock().unwrap().write(buf)
    }

    fn flush(&mut self) -> std::io::Result<()> {
        Ok(())
    }
}

/// A started host, with what it logged while starting.
struct Host {
    app: ModularMonolithApp,
    base: String,
    logs: String,
    server: tokio::task::JoinHandle<()>,
}

impl Host {
    async fn start(db_url: &str, first_admin: Option<(&str, &str)>) -> Self {
        let mut cfg = default_test_config(db_url.to_string());
        cfg.seed_demo_data = false;
        cfg.first_admin_email = first_admin.map(|(email, _)| email.to_string());
        cfg.first_admin_password = first_admin.map(|(_, password)| password.to_string());

        let logs = Logs::default();
        let writer = logs.clone();
        let subscriber = tracing_subscriber::fmt()
            .with_ansi(false)
            .with_writer(move || writer.clone())
            .finish();
        let capture = tracing::subscriber::set_default(subscriber);
        let app = build_app(cfg).await.expect("the host must start");
        drop(capture);

        let logs = String::from_utf8(logs.0.lock().unwrap().clone()).unwrap();
        if let Some((email, password)) = first_admin {
            assert!(!logs.contains(email.trim()) && !logs.contains(password));
        }
        let (base, server) = spawn_http_server(app.router.clone()).await;
        Self {
            app,
            base,
            logs,
            server,
        }
    }

    async fn stop(self) {
        self.server.abort();
        self.app.shutdown().await;
        self.app.pool.close().await;
    }
}

async fn register(client: &Client, base: &str, email: &str, password: &str) {
    let response = client
        .post(format!("{base}/api/users/register"))
        .json(&json!({
            "email": email, "password": password, "firstName": "Ada", "lastName": "Lovelace",
        }))
        .send()
        .await
        .unwrap();
    assert_eq!(response.status(), StatusCode::CREATED);
}

async fn get_status(client: &Client, url: String, token: &str) -> StatusCode {
    let request = client.get(url).bearer_auth(token);
    request.send().await.unwrap().status()
}

async fn admins(pool: &sqlx::PgPool) -> Vec<String> {
    sqlx::query_scalar(
        "SELECT u.email FROM users.user_roles r JOIN users.users u ON u.id = r.user_id WHERE r.role_name = 'Admin'",
    )
    .fetch_all(pool)
    .await
    .unwrap()
}

async fn remove_admins(pool: &sqlx::PgPool) {
    sqlx::query("DELETE FROM users.user_roles WHERE role_name = 'Admin'")
        .execute(pool)
        .await
        .unwrap();
}

#[tokio::test]
async fn local_jwt_first_administrator_comes_from_the_configuration() {
    let Some(db_url) = test_db_url() else {
        return;
    };
    let _guard = DB_TEST_LOCK.lock().await;
    let pool = modular_monolith_common::database::create_pg_pool(&db_url)
        .await
        .expect("connect test db");
    reset_all_schemas(&pool).await;
    let client = Client::new();

    // Nothing configured: nobody is an administrator.
    let host = Host::start(&db_url, None).await;
    register(
        &client,
        &host.base,
        "squatter@example.com",
        "Squatter!Passw0rd",
    )
    .await;
    register(&client, &host.base, "ada@example.com", "Ada!Passw0rd").await;
    assert!(admins(&pool).await.is_empty());
    host.stop().await;

    // Somebody else registered the configured email, or the password is too weak: no administrator,
    // the host still starts.
    let host = Host::start(&db_url, Some(("squatter@example.com", PASSWORD))).await;
    assert!(admins(&pool).await.is_empty());
    assert!(host.logs.contains("ERROR"), "{}", host.logs);
    assert!(
        host.logs.contains("Users.FirstAdminEmailTaken"),
        "{}",
        host.logs
    );
    host.stop().await;
    let host = Host::start(&db_url, Some((EMAIL, "short"))).await;
    assert!(admins(&pool).await.is_empty());
    assert!(host.logs.contains("ERROR"), "{}", host.logs);
    assert!(
        host.logs.contains("must be at least 8 characters"),
        "{}",
        host.logs
    );
    host.stop().await;

    // A deactivated account is not promoted, even with its own password.
    let set_active = async |active: bool| {
        sqlx::query("UPDATE users.users SET is_active = $1 WHERE email = 'ada@example.com'")
            .bind(active)
            .execute(&pool)
            .await
            .unwrap();
    };
    set_active(false).await;
    let host = Host::start(&db_url, Some(("ada@example.com", "Ada!Passw0rd"))).await;
    assert!(admins(&pool).await.is_empty());
    host.stop().await;
    set_active(true).await;

    // The operator's own account is promoted when the configured password is its password.
    let host = Host::start(&db_url, Some((" ADA@example.com ", "Ada!Passw0rd"))).await;
    let response = client
        .post(format!("{}/api/users/login", host.base))
        .json(&json!({ "email": "ada@example.com", "password": "Ada!Passw0rd" }))
        .send()
        .await
        .unwrap();
    assert_eq!(
        response.json::<Value>().await.unwrap()["roles"],
        json!(["Admin"])
    );
    host.stop().await;

    // With an administrator in place the setting does nothing.
    let host = Host::start(&db_url, Some((EMAIL, PASSWORD))).await;
    assert_eq!(admins(&pool).await, ["ada@example.com"]);
    assert!(!host.logs.contains("first administrator"), "{}", host.logs);
    host.stop().await;

    // On a database without one, the account is created and can use an administrator's endpoint.
    remove_admins(&pool).await;
    let host = Host::start(&db_url, Some((EMAIL, PASSWORD))).await;
    let (token, _) = login(&client, &host.base, EMAIL, PASSWORD).await;
    let users = format!("{}/api/users", host.base);
    assert_eq!(get_status(&client, users, &token).await, StatusCode::OK);
    assert_eq!(admins(&pool).await, [EMAIL]);
    host.stop().await;
    pool.close().await;
}

#[tokio::test]
async fn oidc_first_administrator_is_the_configured_subject() {
    let Some(db_url) = test_db_url() else {
        return;
    };
    let _guard = DB_TEST_LOCK.lock().await;
    let (issuer, key, kid, idp) = spawn_mock_oidc_idp().await;
    let client = Client::new();
    let sign = |sub: &str, email: &str| {
        let now = Utc::now().timestamp() as usize;
        let claims = JwtClaims {
            sub: sub.into(),
            uid: None,
            nameid: None,
            email: Some(email.into()),
            given_name: None,
            family_name: None,
            name: None,
            jti: Uuid::now_v7().to_string(),
            iss: issuer.clone(),
            aud: Value::String("modular-monolith-api".into()),
            iat: now,
            exp: now + 3600,
            roles: vec![],
        };
        let mut header = jsonwebtoken::Header::new(jsonwebtoken::Algorithm::EdDSA);
        header.kid = Some(kid.clone());
        jsonwebtoken::encode(&header, &claims, &key).expect("encode EdDSA oidc jwt")
    };
    let start = async |auto_provision: bool, first_admin: Option<&str>| {
        let mut cfg = default_test_config(db_url.clone());
        cfg.seed_demo_data = false;
        cfg.auth_config.mode = "Oidc".into();
        cfg.auth_config.oidc_authority = Some(issuer.clone());
        cfg.auth_config.oidc_audience = Some("modular-monolith-api".into());
        cfg.auth_config.oidc_require_https_metadata = false;
        cfg.auth_config.oidc_auto_provision_users = auto_provision;
        cfg.auth_config.first_admin_oidc_subject = first_admin.map(str::to_string);
        // The LocalJwt settings mean nothing in Oidc mode.
        cfg.first_admin_email = Some("local@example.com".into());
        cfg.first_admin_password = Some(PASSWORD.into());
        let app = build_app(cfg).await.expect("build OIDC app");
        let (base, server) = spawn_http_server(app.router.clone()).await;
        (app, base, server)
    };

    let pool = modular_monolith_common::database::create_pg_pool(&db_url)
        .await
        .expect("connect test db");
    reset_all_schemas(&pool).await;

    // Two users known from auto-provisioning; one of them is the administrator.
    let (app, base, server) = start(true, None).await;
    for (sub, email) in [
        ("auth0|known", "known@example.com"),
        ("auth0|admin", "admin@example.com"),
    ] {
        let me = get_status(&client, format!("{base}/api/users/me"), &sign(sub, email)).await;
        assert_eq!(me, StatusCode::OK);
    }
    server.abort();
    app.shutdown().await;
    app.pool.close().await;
    assert!(admins(&pool).await.is_empty());
    sqlx::query(
        "UPDATE users.user_roles SET role_name = 'Admin' WHERE user_id = (SELECT id FROM users.users WHERE email = 'admin@example.com')",
    )
    .execute(&pool)
    .await
    .unwrap();

    // The status of an administrator's endpoint for the configured subject, without auto-provisioning.
    let first_admin = async |sub: &str, email: &str| {
        let (app, base, server) = start(false, Some(sub)).await;
        let users = format!("{base}/api/users");
        // Another subject is refused, also when it differs only by case or has the same email.
        for (other, other_email) in [
            ("auth0|somebody-else", "else@example.com"),
            (sub.to_uppercase().as_str(), email),
        ] {
            assert_eq!(
                get_status(&client, users.clone(), &sign(other, other_email)).await,
                StatusCode::UNAUTHORIZED
            );
        }
        let status = get_status(&client, users, &sign(sub, email)).await;
        server.abort();
        app.shutdown().await;
        app.pool.close().await;
        status
    };

    // Nobody is promoted while an administrator exists.
    assert_eq!(
        first_admin("auth0|known", "known@example.com").await,
        StatusCode::FORBIDDEN
    );
    // An unknown subject is not even provisioned.
    assert_eq!(
        first_admin("auth0|owner", EMAIL).await,
        StatusCode::UNAUTHORIZED
    );
    let owners: i64 = sqlx::query_scalar("SELECT COUNT(*) FROM users.users WHERE email = $1")
        .bind(EMAIL)
        .fetch_one(&pool)
        .await
        .unwrap();
    assert_eq!(owners, 0);
    assert_eq!(admins(&pool).await, ["admin@example.com"]);

    // Without one, a known user is promoted, and an unknown one is provisioned as administrator.
    for (sub, email) in [("auth0|known", "known@example.com"), ("auth0|owner", EMAIL)] {
        remove_admins(&pool).await;
        assert_eq!(first_admin(sub, email).await, StatusCode::OK);
        assert_eq!(admins(&pool).await, [email]);
    }

    pool.close().await;
    idp.abort();
}
