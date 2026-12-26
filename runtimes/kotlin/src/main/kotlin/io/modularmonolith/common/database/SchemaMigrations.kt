package io.modularmonolith.common.database

import java.net.URI
import java.nio.file.FileSystems
import java.nio.file.Path
import java.security.MessageDigest
import java.sql.SQLException
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText

/**
 * Brings a module's schema up to date: first the baseline `db/<schema>.sql`, then the numbered migrations
 * `db/<schema>/0002_name.sql`, `0003_name.sql`, ... in order. Each one runs once per database, in its own transaction
 * together with its row in `<schema>."__EFMigrationsHistory"`, the table EF Core uses, so any runtime can start on a
 * database another runtime created. A migration that was edited after it was applied is an error.
 */
class SchemaMigrations(
    private val database: Database,
    private val resources: ClassLoader = SchemaMigrations::class.java.classLoader,
) {
    private class Migration(val id: String, val sql: String) {
        /** SHA-256 of the SQL with LF line endings and no surrounding whitespace, the same value in every runtime. */
        val checksum: String = MessageDigest.getInstance("SHA-256")
            .digest(sql.replace("\r\n", "\n").trim(' ', '\t', '\n').toByteArray())
            .toHexString()
    }

    suspend fun apply(schema: String) {
        val migrations = load(schema)
        val nextNumber = number(migrations.size + 1)
        for (migration in migrations) {
            database.transaction { applyOnce(schema, migration, nextNumber) }
        }
    }

    /** The lock lasts until the transaction ends and the history is read under it, so of several instances one runs it. */
    private suspend fun applyOnce(schema: String, migration: Migration, nextNumber: String) {
        val history = "\"$schema\".\"__EFMigrationsHistory\""
        database.advisoryLock(LOCK_KEY)
        if (database.isTrue("SELECT to_regclass(?) IS NOT NULL", history)) {
            addChecksumColumn(history)
            val applied = database.query("SELECT checksum FROM $history WHERE migration_id = ?", migration.id) {
                it.stringOrNull("checksum")
            }
            if (applied.isNotEmpty()) {
                when (applied.single()) {
                    migration.checksum -> Unit
                    // Applied by EF Core or by a version that kept no checksums.
                    null -> recordApplied(history, migration)
                    else -> error(
                        "Schema '$schema': migration ${migration.id} was edited after this database applied it, so the " +
                            "edit was not applied. Restore the original file and put the change in a new migration " +
                            "(${nextNumber}_<name>). Only if this is a disposable local database, recreate it instead.",
                    )
                }
                return
            }
        }
        try {
            database.executeScript(migration.sql)
        } catch (e: SQLException) {
            throw IllegalStateException(
                "Schema '$schema': migration ${migration.id} failed and was rolled back: ${e.message}", e,
            )
        }
        addChecksumColumn(history)
        recordApplied(history, migration)
    }

    /** EF Core creates the table without this column and names the columns it writes, so it is not affected. */
    private suspend fun addChecksumColumn(history: String) {
        database.execute("ALTER TABLE $history ADD COLUMN IF NOT EXISTS checksum character varying(64) NULL")
    }

    /** Writes the history row, or only its checksum when the row exists: the baseline inserts its own. */
    private suspend fun recordApplied(history: String, migration: Migration) {
        database.execute(
            """
            INSERT INTO $history (migration_id, product_version, checksum) VALUES (?, 'sql', ?)
            ON CONFLICT (migration_id) DO UPDATE SET checksum = EXCLUDED.checksum
            """,
            migration.id, migration.checksum,
        )
    }

    /** The baseline followed by the numbered migrations, which must run from 0002 without gaps. */
    private fun load(schema: String): List<Migration> {
        val baseline = checkNotNull(resources.getResource("db/$schema.sql")) { "db/$schema.sql is missing." }.readText()
        val baselineId = checkNotNull(BASELINE_ID.find(baseline)) {
            "db/$schema.sql must end by inserting its own id into \"__EFMigrationsHistory\"."
        }
        val migrations = mutableListOf(Migration(baselineId.groupValues[1], baseline))
        for ((file, sql) in numberedFiles(schema)) {
            val expected = number(migrations.size + 1)
            val name = MIGRATION_FILE.matchEntire(file)?.groupValues?.get(1)
            check(name != null && name.startsWith("${expected}_")) {
                "Unexpected migration file db/$schema/$file: migrations are named NNNN_snake_case_name.sql and " +
                    "numbered from 0002 without gaps or duplicates, so the next one here is ${expected}_<name>.sql."
            }
            migrations += Migration(name, sql)
        }
        return migrations
    }

    /** The `.sql` files in `db/<schema>/` on the class path, inside the application's jar or in a build directory. */
    private fun numberedFiles(schema: String): List<Pair<String, String>> =
        resources.getResources("db/$schema").asSequence().flatMap { url ->
            val uri = url.toURI()
            if (uri.scheme == "jar") {
                val (jar, entry) = uri.toString().split("!", limit = 2)
                FileSystems.newFileSystem(URI(jar), emptyMap<String, Any>()).use { readSqlFiles(it.getPath(entry)) }
            } else {
                readSqlFiles(Path.of(uri))
            }
        }.sortedBy { it.first }.toList()

    private fun readSqlFiles(directory: Path): List<Pair<String, String>> =
        directory.listDirectoryEntries("*.sql").map { it.name to it.readText() }

    private fun number(value: Int) = value.toString().padStart(4, '0')

    private companion object {
        /** Serialises migrations across every runtime and instance that shares the database. */
        const val LOCK_KEY = "modular-monolith:migrations"

        /** The history row the baseline itself records, the one EF Core writes for InitialCreate. */
        val BASELINE_ID =
            Regex("\"__EFMigrationsHistory\" \\(migration_id, product_version\\)\\s+VALUES \\('([^']+)'")
        val MIGRATION_FILE = Regex("(\\d{4}_[a-z0-9_]+)\\.sql")
    }
}
