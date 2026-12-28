use std::future::Future;
use std::time::Duration;

use jsonwebtoken::{decode, Algorithm, DecodingKey, Validation};
use modular_monolith_api::build_app;
use modular_monolith_common::database::create_pg_pool;
use modular_monolith_modules::inventory::features::get_purchase_orders::GetPurchaseOrdersHandler;
use modular_monolith_modules::users::features::get_users::GetUsersHandler;
use modular_monolith_modules::users::features::login_user::{LoginUserCommand, LoginUserHandler};
use serde_json::json;
use sqlx::PgPool;

use super::{default_test_config, TestDatabase};

/// Commit only once the request is waiting on this transaction's lock.
async fn while_holding<T>(
    pool: &PgPool,
    lock: &'static str,
    change: &'static str,
    request: impl Future<Output = T>,
) -> T {
    let mut tx = pool.begin().await.unwrap();
    for statement in [lock, change] {
        sqlx::query(statement).execute(&mut *tx).await.unwrap();
    }
    commit_when_blocked(pool, tx, request).await
}

pub(super) async fn commit_when_blocked<T>(
    pool: &PgPool,
    mut tx: sqlx::Transaction<'_, sqlx::Postgres>,
    request: impl Future<Output = T>,
) -> T {
    let pid: i32 = sqlx::query_scalar("SELECT pg_backend_pid()")
        .fetch_one(&mut *tx)
        .await
        .unwrap();
    let commit = async {
        loop {
            let blocked: bool = sqlx::query_scalar(
                "SELECT EXISTS(SELECT 1 FROM pg_stat_activity
                 WHERE datname = current_database() AND wait_event_type = 'Lock'
                   AND $1 = ANY(pg_blocking_pids(pid)))",
            )
            .bind(pid)
            .fetch_one(pool)
            .await
            .unwrap();
            if blocked {
                tx.commit().await.unwrap();
                break;
            }
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
    };
    let (result, released) = tokio::join!(
        request,
        tokio::time::timeout(Duration::from_secs(10), commit)
    );
    released.expect("request should wait for the held lock");
    result
}

#[tokio::test]
#[ignore = "needs APP_TEST_DATABASE_URL"]
async fn login_uses_current_access_after_verification() {
    let db = TestDatabase::create("login_snapshot").await;
    let app = build_app(default_test_config(db.url.clone()))
        .await
        .unwrap();
    let auth = &app.users.auth_config;
    let login = || async {
        // A fresh connection prepares the permission query after checking the password.
        let pool = create_pg_pool(&db.url).await.unwrap();
        let result = LoginUserHandler::handle(
            &pool,
            auth,
            LoginUserCommand {
                email: "buyer@example.com".into(),
                password: "Demo!Buyer123".into(),
            },
        )
        .await;
        pool.close().await;
        result
    };
    const LOCK: &str = "LOCK TABLE users.role_permissions IN ACCESS EXCLUSIVE MODE";
    let profile = while_holding(
        &app.pool,
        LOCK,
        "UPDATE users.user_roles SET role_name = 'CatalogManager'
         WHERE user_id = (SELECT id FROM users.users WHERE email = 'buyer@example.com')",
        login(),
    )
    .await
    .unwrap();
    assert_eq!(profile.roles, ["CatalogManager"]);
    assert!(profile.permissions.iter().any(|p| p == "catalog:modify"));
    // The middleware deliberately skips role claims. Check what was actually signed.
    let mut validation = Validation::new(Algorithm::HS512);
    validation.set_audience(&[&auth.jwt_audience]);
    validation.set_issuer(&[&auth.jwt_issuer]);
    let key = DecodingKey::from_secret(auth.jwt_secret_key.as_bytes()).unwrap();
    let token = decode::<serde_json::Value>(&profile.access_token, &key, &validation).unwrap();
    assert_eq!(token.claims["roles"], json!(profile.roles));

    sqlx::query("DELETE FROM users.user_roles WHERE user_id = (SELECT id FROM users.users WHERE email = 'buyer@example.com')")
        .execute(&app.pool).await.unwrap();
    let empty = login().await.unwrap();
    assert!(empty.roles.is_empty() && empty.permissions.is_empty());
    let error = while_holding(
        &app.pool,
        LOCK,
        "UPDATE users.users SET is_active = false WHERE email = 'buyer@example.com'",
        login(),
    )
    .await
    .unwrap_err();
    assert_eq!(error.code, "Users.Deactivated");
    app.shutdown().await;
    app.pool.close().await;
}

#[tokio::test]
#[ignore = "needs APP_TEST_DATABASE_URL"]
async fn count_and_page_share_a_snapshot() {
    let db = TestDatabase::create("page_snapshot").await;
    let mut cfg = default_test_config(db.url.clone());
    cfg.seed_demo_data = false;
    let app = build_app(cfg).await.unwrap();
    let pool = &app.pool;
    // Pause the count after its snapshot is taken, then commit a second matching row.
    for statement in [
        "ALTER TABLE users.users RENAME TO source_users",
        "CREATE VIEW users.users AS SELECT u.* FROM users.source_users u
            CROSS JOIN (SELECT pg_advisory_xact_lock_shared(69)) pause",
        "ALTER TABLE inventory.purchase_orders RENAME TO source_orders",
        "CREATE VIEW inventory.purchase_orders AS SELECT p.* FROM inventory.source_orders p
            CROSS JOIN (SELECT pg_advisory_xact_lock_shared(69)) pause",
        "INSERT INTO inventory.stock_items (id, product_id, sku, product_name, quantity_on_hand, quantity_reserved, reorder_threshold, is_discontinued, updated_at_utc)
            VALUES (gen_random_uuid(), gen_random_uuid(), 'TEST', 'Test', 0, 0, 0, false, now())",
    ] {
        sqlx::query(statement).execute(pool).await.unwrap();
    }
    const LOCK: &str = "SELECT pg_advisory_xact_lock(69)";
    const USER: &str = "INSERT INTO users.source_users (id, email, first_name, last_name, identity_id, is_active, created_at_utc)
        VALUES (gen_random_uuid(), gen_random_uuid()::text, 'Test', 'User', gen_random_uuid()::text, true, now())";
    const ORDER: &str = "INSERT INTO inventory.source_orders (id, product_id, supplier, ordered_quantity, received_quantity, status, created_at_utc, updated_at_utc)
        SELECT gen_random_uuid(), product_id, 'Test', 1, 0, 'Open', now(), now() FROM inventory.stock_items";

    sqlx::query(USER).execute(pool).await.unwrap();
    let users = |page: i32| {
        GetUsersHandler::handle(
            pool,
            serde_json::from_value(json!({"page":page, "pageSize":10})).unwrap(),
        )
    };
    let first = while_holding(pool, LOCK, USER, users(1)).await.unwrap();
    assert_eq!((first.items.len(), first.total_count), (1, 1));
    let empty = users(2).await.unwrap();
    assert_eq!((empty.items.len(), empty.total_count), (0, 2));

    sqlx::query(ORDER).execute(pool).await.unwrap();
    let orders = |page| GetPurchaseOrdersHandler::handle(pool, None, None, Some(page), Some(10));
    let first = while_holding(pool, LOCK, ORDER, orders(1)).await.unwrap();
    assert_eq!((first.items.len(), first.total_count), (1, 1));
    let empty = orders(2).await.unwrap();
    assert_eq!((empty.items.len(), empty.total_count), (0, 2));
    app.shutdown().await;
    app.pool.close().await;
}
