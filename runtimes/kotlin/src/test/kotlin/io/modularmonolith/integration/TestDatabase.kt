package io.modularmonolith.integration

import io.modularmonolith.common.AppConfig
import io.modularmonolith.common.DatabaseSettings
import io.modularmonolith.common.database.Database
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import kotlin.uuid.Uuid

/** Runs only where `APP_TEST_DATABASE_URL` names a PostgreSQL server; `verify.sh` starts one. */
@EnabledIfEnvironmentVariable(named = "APP_TEST_DATABASE_URL", matches = ".+")
annotation class NeedsPostgres

/** An empty database of its own for one test class, so classes neither see each other's rows nor need a cleanup. */
class TestDatabase : AutoCloseable {
    private val name = "test_${Uuid.random().toHexString()}"

    /** The `postgres://` URL of the new database, for a host's configuration. */
    val url: String = SERVER_URL.substringBeforeLast('/') + "/$name"
    private val settings: DatabaseSettings = AppConfig.parseDatabase(url)
    val database: Database by lazy { Database.connect(settings) }

    init {
        onServer("CREATE DATABASE $name")
    }

    override fun close() {
        database.close()
        onServer("DROP DATABASE $name WITH (FORCE)")
    }

    private fun onServer(sql: String) = runBlocking {
        Database.connect(AppConfig.parseDatabase(SERVER_URL)).use { it.executeScript(sql) }
    }

    private companion object {
        val SERVER_URL: String = System.getenv("APP_TEST_DATABASE_URL").substringBefore('?')
    }
}
