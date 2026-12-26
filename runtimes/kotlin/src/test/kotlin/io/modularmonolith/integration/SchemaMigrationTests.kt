package io.modularmonolith.integration

import io.modularmonolith.common.database.SchemaMigrations
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import java.net.URLClassLoader
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import org.junit.jupiter.api.io.TempDir

@NeedsPostgres
class SchemaMigrationTests {
    @TempDir
    lateinit var directory: Path

    private val test = TestDatabase()
    private val baseline = """
        CREATE SCHEMA demo;
        CREATE TABLE demo."__EFMigrationsHistory" (migration_id varchar(150) PRIMARY KEY, product_version varchar(32) NOT NULL);
        CREATE TABLE demo.items (id int);
        INSERT INTO demo."__EFMigrationsHistory" (migration_id, product_version)
        VALUES ('20260101000000_InitialCreate', '10.0');
        """

    @AfterTest
    fun close() = test.close()

    private fun file(path: String, sql: String) {
        directory.resolve("db/$path").apply { parent.createDirectories() }.writeText(sql)
    }

    private suspend fun migrate() = URLClassLoader(arrayOf(directory.toUri().toURL()), null).use {
        SchemaMigrations(test.database, it).apply("demo")
    }

    private suspend fun history() =
        test.database.query("SELECT migration_id FROM demo.\"__EFMigrationsHistory\" ORDER BY migration_id") {
            it.string("migration_id")
        }

    @Test
    fun `applies the baseline and the numbered migrations once, also from several instances`() = runBlocking {
        file("demo.sql", baseline)
        file("demo/0002_add_name.sql", "ALTER TABLE demo.items ADD COLUMN name text;")
        List(4) { async { migrate() } }.awaitAll()
        file("demo/0003_add_note.sql", "ALTER TABLE demo.items ADD COLUMN note text;")
        migrate()
        assertEquals(listOf("0002_add_name", "0003_add_note", "20260101000000_InitialCreate"), history())
    }

    @Test
    fun `refuses an applied migration that was edited`() = runBlocking {
        file("demo.sql", baseline)
        migrate()
        file("demo.sql", baseline.replace("\n", "\r\n") + "\n")
        migrate()
        file("demo.sql", "$baseline SELECT 1;")
        val failure = assertFailsWith<IllegalStateException> { migrate() }
        assertContains(failure.message.orEmpty(), "was edited after this database applied it")
        assertContains(failure.message.orEmpty(), "0002_<name>")
    }

    @Test
    fun `adopts a database that EF Core created`() = runBlocking {
        file("demo.sql", baseline)
        test.database.executeScript(baseline)
        migrate()
        assertEquals(
            0, test.database.query("SELECT 1 AS one FROM demo.\"__EFMigrationsHistory\" WHERE checksum IS NULL") { 1 }.size,
        )
    }

    @Test
    fun `a failing migration leaves nothing behind`() = runBlocking {
        file("demo.sql", baseline)
        file("demo/0002_bad.sql", "ALTER TABLE demo.items ADD COLUMN name text; SELECT nope;")
        assertContains(assertFailsWith<IllegalStateException> { migrate() }.message.orEmpty(), "0002_bad failed")
        assertEquals(listOf("20260101000000_InitialCreate"), history())
        file("demo/0002_bad.sql", "ALTER TABLE demo.items ADD COLUMN name text;")
        migrate()
        assertEquals(2, history().size)
    }

    @Test
    fun `refuses gaps and badly named files`() = runBlocking<Unit> {
        file("demo.sql", baseline)
        file("demo/0003_gap.sql", "SELECT 1;")
        assertContains(assertFailsWith<IllegalStateException> { migrate() }.message.orEmpty(), "0002_<name>.sql")
    }
}
