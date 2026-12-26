//! The migration runner against a real PostgreSQL (`APP_TEST_DATABASE_URL`), in a schema of its own.

use modular_monolith_common::database::create_pg_pool;
use modular_monolith_common::migrations::{apply_module_schema, MigrationFile};
use sqlx::PgPool;
use tokio::sync::{Mutex, MutexGuard};

static SCHEMA_LOCK: Mutex<()> = Mutex::const_new(());

const SCHEMA: &str = "migration_test";
const BASELINE: &str = r#"
CREATE SCHEMA IF NOT EXISTS migration_test;
CREATE TABLE IF NOT EXISTS migration_test."__EFMigrationsHistory" (
    migration_id character varying(150) NOT NULL PRIMARY KEY,
    product_version character varying(32) NOT NULL
);
CREATE TABLE IF NOT EXISTS migration_test.widgets (id integer PRIMARY KEY, legacy text NULL);
INSERT INTO migration_test."__EFMigrationsHistory" (migration_id, product_version)
VALUES ('20260101000000_InitialCreate', '11.0.0')
ON CONFLICT DO NOTHING;
"#;
const ADD_COLOR: MigrationFile = (
    "0002_add_color.sql",
    "ALTER TABLE migration_test.widgets ADD COLUMN color text NOT NULL DEFAULT 'red';\n-- end\n",
);
const DROP_LEGACY: MigrationFile = (
    "0003_drop_legacy.sql",
    "ALTER TABLE migration_test.widgets DROP COLUMN legacy;\nINSERT INTO migration_test.widgets (id) VALUES (100);",
);
const FAILS_HALFWAY: MigrationFile = (
    "0003_fails.sql",
    "INSERT INTO migration_test.widgets (id) VALUES (200);\nSELECT 1 / 0;",
);

const APPLIED: &str = r#"SELECT string_agg(migration_id, ',' ORDER BY migration_id) FROM migration_test."__EFMigrationsHistory""#;
const WIDGETS: &str =
    "SELECT coalesce(string_agg(id::text, ',' ORDER BY id), '') FROM migration_test.widgets";

/// A pool on a database without the test schema. Panics when no test database is configured.
async fn fresh_pool() -> (PgPool, MutexGuard<'static, ()>) {
    let url = std::env::var("APP_TEST_DATABASE_URL")
        .ok()
        .filter(|url| !url.trim().is_empty())
        .expect("APP_TEST_DATABASE_URL is not set");
    let guard = SCHEMA_LOCK.lock().await;
    let pool = create_pg_pool(&url).await.expect("test database");
    drop_schema(&pool).await;
    (pool, guard)
}

async fn drop_schema(pool: &PgPool) {
    execute(pool, "DROP SCHEMA IF EXISTS migration_test CASCADE").await;
}

async fn execute(pool: &PgPool, sql: &'static str) {
    sqlx::raw_sql(sql).execute(pool).await.expect(sql);
}

async fn value(pool: &PgPool, sql: &'static str) -> String {
    sqlx::query_scalar(sql).fetch_one(pool).await.expect(sql)
}

async fn migrate(pool: &PgPool, files: &[MigrationFile]) -> Result<(), String> {
    apply_module_schema(pool, SCHEMA, BASELINE, files).await
}

#[tokio::test]
#[ignore = "needs APP_TEST_DATABASE_URL"]
async fn migrations_run_in_order_on_a_fresh_database_and_only_once() {
    let (pool, _guard) = fresh_pool().await;
    migrate(&pool, &[ADD_COLOR, DROP_LEGACY])
        .await
        .expect("fresh database");
    assert_eq!(
        value(&pool, APPLIED).await,
        "0002_add_color,0003_drop_legacy,20260101000000_InitialCreate"
    );
    assert_eq!(
        value(&pool, r#"SELECT count(*)::text FROM migration_test."__EFMigrationsHistory" WHERE length(checksum) = 64"#).await,
        "3"
    );

    // None of the additive statements can run twice, and re-running the baseline would recreate what they dropped.
    migrate(&pool, &[ADD_COLOR, DROP_LEGACY])
        .await
        .expect("second start");
    assert_eq!(value(&pool, WIDGETS).await, "100");
    assert_eq!(
        value(&pool, "SELECT string_agg(column_name, ',' ORDER BY column_name) FROM information_schema.columns WHERE table_schema = 'migration_test' AND table_name = 'widgets'").await,
        "color,id"
    );
    drop_schema(&pool).await;
}

#[tokio::test]
#[ignore = "needs APP_TEST_DATABASE_URL"]
async fn an_existing_database_keeps_its_rows_and_gets_only_the_new_migration() {
    let (pool, _guard) = fresh_pool().await;
    // What EF Core or an older version leaves behind: the baseline, no checksum column, and a migration this
    // runtime does not know.
    execute(&pool, BASELINE).await;
    execute(
        &pool,
        r#"INSERT INTO migration_test.widgets (id) VALUES (1), (2);
           INSERT INTO migration_test."__EFMigrationsHistory" VALUES ('20270101000000_AddedByEfCore', '11.0.0');"#,
    )
    .await;

    migrate(&pool, &[ADD_COLOR])
        .await
        .expect("existing database");
    assert_eq!(value(&pool, WIDGETS).await, "1,2");
    assert_eq!(
        value(
            &pool,
            "SELECT string_agg(color, ',') FROM migration_test.widgets"
        )
        .await,
        "red,red"
    );
    assert_eq!(
        value(&pool, APPLIED).await,
        "0002_add_color,20260101000000_InitialCreate,20270101000000_AddedByEfCore"
    );
    assert_eq!(
        value(&pool, r#"SELECT migration_id FROM migration_test."__EFMigrationsHistory" WHERE checksum IS NULL"#).await,
        "20270101000000_AddedByEfCore"
    );
    drop_schema(&pool).await;
}

#[tokio::test]
#[ignore = "needs APP_TEST_DATABASE_URL"]
async fn an_edited_migration_is_refused_and_line_endings_are_not_an_edit() {
    let (pool, _guard) = fresh_pool().await;
    let windows = |sql: &str| -> &'static str { sql.replace('\n', "\r\n").leak() };
    migrate(&pool, &[ADD_COLOR]).await.expect("first start");
    apply_module_schema(
        &pool,
        SCHEMA,
        windows(BASELINE),
        &[(ADD_COLOR.0, windows(ADD_COLOR.1))],
    )
    .await
    .expect("a Windows checkout");

    let edited_color: &'static str = ADD_COLOR.1.replace("red", "blue").leak();
    let edited_baseline: &'static str = BASELINE.replace("legacy text", "legacy integer").leak();
    for (edited, baseline, color) in [
        ("0002_add_color", BASELINE, edited_color),
        ("20260101000000_InitialCreate", edited_baseline, ADD_COLOR.1),
    ] {
        let error = apply_module_schema(&pool, SCHEMA, baseline, &[(ADD_COLOR.0, color)])
            .await
            .expect_err("an edited migration");
        for part in [
            "migration_test",
            &format!("{edited} was edited"),
            "0003_<name>",
            "disposable local database",
        ] {
            assert!(error.contains(part), "{error:?} does not mention {part:?}");
        }
    }
    drop_schema(&pool).await;
}

#[tokio::test]
#[ignore = "needs APP_TEST_DATABASE_URL"]
async fn a_failing_migration_rolls_back_and_keeps_the_earlier_ones() {
    let (pool, _guard) = fresh_pool().await;
    let error = migrate(&pool, &[ADD_COLOR, FAILS_HALFWAY])
        .await
        .expect_err("a failing migration");
    assert!(
        error.contains("0003_fails failed and was rolled back"),
        "{error}"
    );
    assert_eq!(
        value(&pool, APPLIED).await,
        "0002_add_color,20260101000000_InitialCreate"
    );
    assert_eq!(value(&pool, WIDGETS).await, "");

    migrate(&pool, &[ADD_COLOR, (FAILS_HALFWAY.0, DROP_LEGACY.1)])
        .await
        .expect("the corrected migration");
    assert_eq!(value(&pool, WIDGETS).await, "100");
    drop_schema(&pool).await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "needs APP_TEST_DATABASE_URL"]
async fn instances_starting_together_apply_each_migration_once() {
    let (pool, _guard) = fresh_pool().await;
    let instances: Vec<_> = (0..4)
        .map(|_| {
            let pool = pool.clone();
            tokio::spawn(async move { migrate(&pool, &[ADD_COLOR, DROP_LEGACY]).await })
        })
        .collect();
    for instance in instances {
        instance.await.expect("task").expect("concurrent start");
    }
    assert_eq!(
        value(&pool, APPLIED).await,
        "0002_add_color,0003_drop_legacy,20260101000000_InitialCreate"
    );
    assert_eq!(value(&pool, WIDGETS).await, "100");
    drop_schema(&pool).await;
}
