//! Applies a module's schema: its baseline and the numbered migrations that follow it.

use sha2::{Digest, Sha256};
use sqlx::{AssertSqlSafe, PgPool};

/// Serialises schema migrations across every runtime and instance that shares the database.
const MIGRATION_LOCK_KEY: &str = "modular-monolith:migrations";

/// A numbered migration file and its SQL: `("0002_add_note.sql", include_str!("0002_add_note.sql"))`.
pub type MigrationFile = (&'static str, &'static str);

struct Migration {
    id: &'static str,
    sql: &'static str,
}

impl Migration {
    /// SHA-256 of the SQL without surrounding whitespace and with LF line endings, so a Windows checkout and
    /// every runtime get the same value.
    fn checksum(&self) -> String {
        let sql = self.sql.replace("\r\n", "\n");
        Sha256::digest(sql.trim_matches([' ', '\t', '\n']).as_bytes())
            .iter()
            .map(|byte| format!("{byte:02x}"))
            .collect()
    }
}

/// Brings a module's schema up to date: first the baseline (`schema.sql`), then the numbered migrations in order.
/// Each one runs once per database, in its own transaction together with its row in
/// `<schema>."__EFMigrationsHistory"`, the table EF Core uses, so any runtime can start on a database another
/// runtime created. A migration that was edited after it was applied is an error.
pub async fn apply_module_schema(
    pool: &PgPool,
    schema: &str,
    baseline: &'static str,
    files: &[MigrationFile],
) -> Result<(), String> {
    let migrations = load(baseline, files).map_err(|e| format!("Schema '{schema}': {e}"))?;
    for migration in &migrations {
        apply(pool, schema, migration, migrations.len() + 1)
            .await
            .map_err(|e| format!("Schema '{schema}': {e}"))?;
    }
    Ok(())
}

/// The baseline followed by the numbered migrations, which must run from 0002 without gaps.
fn load(baseline: &'static str, files: &[MigrationFile]) -> Result<Vec<Migration>, String> {
    let id = baseline_id(baseline)
        .ok_or("the baseline must end by inserting its own id into \"__EFMigrationsHistory\"")?;
    let mut migrations = vec![Migration { id, sql: baseline }];
    for &(file, sql) in files {
        let number = format!("{:04}", migrations.len() + 1);
        let id = file
            .strip_suffix(".sql")
            .filter(|id| {
                id.strip_prefix(&number)
                    .and_then(|rest| rest.strip_prefix('_'))
                    .is_some_and(|name| {
                        !name.is_empty()
                            && name
                                .chars()
                                .all(|c| matches!(c, 'a'..='z' | '0'..='9' | '_'))
                    })
            })
            .ok_or_else(|| {
                format!(
                    "unexpected migration file {file}: migrations are named NNNN_snake_case_name.sql and numbered \
                     from 0002 without gaps or duplicates, so the one in this position is {number}_<name>.sql"
                )
            })?;
        migrations.push(Migration { id, sql });
    }
    Ok(migrations)
}

/// The id in the history row that the baseline itself records, the one EF Core writes for `InitialCreate`.
fn baseline_id(baseline: &'static str) -> Option<&'static str> {
    let (_, row) =
        baseline.rsplit_once("\"__EFMigrationsHistory\" (migration_id, product_version)")?;
    let (id, _) = row
        .trim_start()
        .strip_prefix("VALUES ('")?
        .split_once('\'')?;
    Some(id)
}

/// Runs one migration unless the history already holds it. The advisory lock lasts until the transaction ends and
/// the history is read under it, so of several instances starting together one runs it.
async fn apply(
    pool: &PgPool,
    schema: &str,
    migration: &Migration,
    next_number: usize,
) -> Result<(), String> {
    let Migration { id, sql } = *migration;
    let checksum = migration.checksum();
    let history = format!("\"{schema}\".\"__EFMigrationsHistory\"");
    // EF Core creates the history table without this column and names the columns it writes, so it is not affected.
    let add_checksum = format!(
        "ALTER TABLE {history} ADD COLUMN IF NOT EXISTS checksum character varying(64) NULL"
    );
    let failed = |e: sqlx::Error| format!("migration {id} failed and was rolled back: {e}");

    // Dropping the transaction on an early return rolls it back.
    let mut tx = pool.begin().await.map_err(failed)?;
    sqlx::query("SELECT pg_advisory_xact_lock(hashtextextended($1, 0))")
        .bind(MIGRATION_LOCK_KEY)
        .execute(&mut *tx)
        .await
        .map_err(failed)?;
    let history_exists: bool = sqlx::query_scalar("SELECT to_regclass($1) IS NOT NULL")
        .bind(&history)
        .fetch_one(&mut *tx)
        .await
        .map_err(failed)?;

    if history_exists {
        sqlx::raw_sql(AssertSqlSafe(add_checksum.clone()))
            .execute(&mut *tx)
            .await
            .map_err(failed)?;
        let applied: Option<Option<String>> = sqlx::query_scalar(AssertSqlSafe(format!(
            "SELECT checksum FROM {history} WHERE migration_id = $1"
        )))
        .bind(id)
        .fetch_optional(&mut *tx)
        .await
        .map_err(failed)?;
        match applied {
            None => {}
            // Applied by EF Core or by a version that kept no checksums.
            Some(None) => {
                sqlx::query(AssertSqlSafe(format!(
                    "UPDATE {history} SET checksum = $1 WHERE migration_id = $2"
                )))
                .bind(checksum)
                .bind(id)
                .execute(&mut *tx)
                .await
                .map_err(failed)?;
                return tx.commit().await.map_err(failed);
            }
            Some(Some(applied)) if applied == checksum => {
                return tx.commit().await.map_err(failed);
            }
            Some(Some(_)) => {
                return Err(format!(
                    "migration {id} was edited after this database applied it, so the edit was not applied. \
                     Restore the original file and put the change in a new migration ({next_number:04}_<name>). \
                     Only if this is a disposable local database, recreate it instead."
                ));
            }
        }
    }

    sqlx::raw_sql(sql).execute(&mut *tx).await.map_err(failed)?;
    sqlx::raw_sql(AssertSqlSafe(add_checksum))
        .execute(&mut *tx)
        .await
        .map_err(failed)?;
    // The baseline has already inserted its own row.
    sqlx::query(AssertSqlSafe(format!(
        "INSERT INTO {history} (migration_id, product_version, checksum) VALUES ($1, 'sql', $2) \
         ON CONFLICT (migration_id) DO UPDATE SET checksum = EXCLUDED.checksum"
    )))
    .bind(id)
    .bind(checksum)
    .execute(&mut *tx)
    .await
    .map_err(failed)?;
    tx.commit().await.map_err(failed)
}

#[cfg(test)]
mod tests {
    use super::load;

    const BASELINE: &str = "INSERT INTO t.\"__EFMigrationsHistory\" (migration_id, product_version)\r\nVALUES ('2026_InitialCreate', '11.0.0');";

    #[test]
    fn migrations_are_numbered_from_0002_without_gaps() {
        let loaded = load(BASELINE, &[("0002_a.sql", ""), ("0003_b.sql", "")]).expect("in order");
        let ids: Vec<&str> = loaded.iter().map(|m| m.id).collect();
        assert_eq!(ids, ["2026_InitialCreate", "0002_a", "0003_b"]);

        for (unexpected, files) in [
            ("0003_b.sql", vec!["0003_b.sql"]),
            ("0002_b.sql", vec!["0002_a.sql", "0002_b.sql"]),
            ("0004_c.sql", vec!["0002_a.sql", "0004_c.sql"]),
            ("0003_b.sql", vec!["0003_b.sql", "0002_a.sql"]),
            ("0002-A.sql", vec!["0002-A.sql"]),
            ("0002_.sql", vec!["0002_.sql"]),
            ("0002_a", vec!["0002_a"]),
        ] {
            let files: Vec<_> = files.into_iter().map(|file| (file, "")).collect();
            let error = load(BASELINE, &files)
                .err()
                .unwrap_or_else(|| panic!("{files:?} was accepted"));
            assert!(
                error.contains(&format!("unexpected migration file {unexpected}:")),
                "{error}"
            );
        }
    }

    #[test]
    fn a_baseline_must_record_its_own_id() {
        let error = load("CREATE SCHEMA t;", &[]).err().expect("no history row");
        assert!(error.contains("inserting its own id"), "{error}");
    }
}
