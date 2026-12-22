use modular_monolith_common::migrations::{apply_module_schema, MigrationFile};
use sqlx::PgPool;

/// The schema this module owns; every table it touches lives here.
pub(crate) const SCHEMA: &str = "shipments";

/// The module's baseline, generated from the .NET EF Core `InitialCreate` by `scripts/SyncRuntimeSchemas.cs`.
/// It records the same `__EFMigrationsHistory` row, so any runtime can start on a database another runtime created.
const BASELINE: &str = include_str!("schema.sql");

/// The numbered migration files next to `schema.sql`, oldest first. Append one per schema change and never edit
/// one that a database has already applied:
/// `("0002_add_note.sql", include_str!("0002_add_note.sql")),`
const MIGRATIONS: &[MigrationFile] = &[];

pub async fn migrate_shipments_schema(pool: &PgPool) -> Result<(), String> {
    apply_module_schema(pool, SCHEMA, BASELINE, MIGRATIONS).await
}
