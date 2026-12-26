package io.modularmonolith.common.database

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import io.modularmonolith.common.DatabaseSettings
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.sql.Connection
import java.sql.PreparedStatement
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Plain SQL over a pooled JDBC driver, as suspending functions. JDBC blocks its thread, so every call runs on one
 * dispatcher that has as many threads as the pool has connections, never on a thread that serves HTTP.
 *
 * [transaction] keeps its connection in the coroutine context, and every call inside it uses that connection:
 * repositories need no connection parameter, and a use case called by an inbox handler joins the inbox transaction.
 */
class Database(private val dataSource: HikariDataSource) : AutoCloseable {
    val poolSize: Int = dataSource.maximumPoolSize
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(poolSize, "jdbc")

    // Callers wait for a connection here, suspended. Waiting inside the pool would block the dispatcher's threads, and
    // the transactions that hold the connections need one of those threads to finish.
    private val permits = Semaphore(poolSize)
    private val searchPermits = Semaphore(2)

    /** Searches across all customers can scan a whole table. Wait for a turn before borrowing a connection. */
    suspend fun <T> limitSearch(acrossCustomers: Boolean, run: suspend () -> T): T =
        if (acrossCustomers) searchPermits.withPermit { run() } else run()

    /**
     * Runs [block] in a transaction and commits when it returns, also when it returns a domain error; an exception
     * rolls back. Inside another transaction it joins that one. The block may suspend, but must not use the database
     * from several coroutines at the same time: they would share one connection.
     */
    suspend fun <T> transaction(block: suspend () -> T): T {
        if (activeTransaction() != null) {
            return block()
        }
        return withConnection { connection ->
            val transaction = ActiveTransaction(connection)
            connection.autoCommit = false
            val result = try {
                withContext(transaction) { block() }.also { connection.commit() }
            } catch (failure: Throwable) {
                runCatching { connection.rollback() }.onFailure(failure::addSuppressed)
                throw failure
            }
            transaction.afterCommit.forEach { it() }
            result
        }
    }

    /** Runs [block] so that its database calls do not join the caller's transaction. */
    suspend fun <T> outsideTransaction(block: suspend () -> T): T = withContext(ActiveTransaction(null)) { block() }

    /** Runs [action] once the current transaction has committed, or now when there is none. */
    suspend fun afterCommit(action: () -> Unit) {
        val transaction = activeTransaction()
        if (transaction == null) action() else transaction.afterCommit += action
    }

    suspend fun <T> query(sql: String, vararg args: Any?, map: (Row) -> T): List<T> = prepared(sql, args) { statement ->
        statement.executeQuery().use { result ->
            val row = Row(result)
            buildList { while (result.next()) add(map(row)) }
        }
    }

    /** The first row, or null when there is none. */
    suspend fun <T : Any> queryOne(sql: String, vararg args: Any?, map: (Row) -> T): T? =
        query(sql, *args, map = map).firstOrNull()

    /** Runs a query that returns one boolean, such as `SELECT EXISTS (...)`. */
    suspend fun isTrue(sql: String, vararg args: Any?): Boolean = prepared(sql, args) { statement ->
        statement.executeQuery().use { it.next() && it.getBoolean(1) }
    }

    /** Runs a statement and returns how many rows it changed. */
    suspend fun execute(sql: String, vararg args: Any?): Int = prepared(sql, args) { statement ->
        if (statement.execute()) 0 else statement.updateCount
    }

    /** Runs one statement for each of [rows], in a single round trip. */
    suspend fun executeBatch(sql: String, rows: List<List<Any?>>) {
        if (rows.isEmpty()) return
        prepared(sql, emptyArray()) { statement ->
            for (row in rows) {
                statement.bind(row)
                statement.addBatch()
            }
            statement.executeBatch()
        }
    }

    /** Runs SQL text that may hold several statements and takes no parameters. */
    suspend fun executeScript(sql: String) {
        onConnection { connection -> connection.createStatement().use { it.execute(sql) } }
    }

    /**
     * Takes the advisory lock named [key] until the transaction ends. Every runtime derives the lock from the same
     * text, so instances in different languages exclude each other.
     */
    suspend fun advisoryLock(key: String) {
        check(activeTransaction() != null) { "An advisory lock is only held inside a transaction." }
        execute("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", key)
    }

    private suspend fun <T> prepared(sql: String, args: Array<out Any?>, run: (PreparedStatement) -> T): T =
        onConnection { connection ->
            connection.prepareStatement(sql).use { statement ->
                statement.bind(args.asList())
                run(statement)
            }
        }

    private suspend fun <T> onConnection(run: (Connection) -> T): T {
        val connection = activeTransaction()?.connection ?: return withConnection { run(it) }
        return withContext(dispatcher) { run(connection) }
    }

    private suspend fun <T> withConnection(run: suspend (Connection) -> T): T = permits.withPermit {
        withContext(dispatcher) { dataSource.connection.use { run(it) } }
    }

    private suspend fun activeTransaction(): ActiveTransaction? =
        currentCoroutineContext()[ActiveTransaction]?.takeIf { it.connection != null }

    override fun close() = dataSource.close()

    /** The transaction of the calling coroutine; without a [connection] it hides an outer one. */
    private class ActiveTransaction(val connection: Connection?) : AbstractCoroutineContextElement(ActiveTransaction) {
        val afterCommit = mutableListOf<() -> Unit>()

        companion object Key : CoroutineContext.Key<ActiveTransaction>
    }

    companion object {
        /** Every runtime caps its pool at 64 connections, so they offer PostgreSQL the same concurrency. */
        private const val MAX_POOL_SIZE = 64

        fun connect(settings: DatabaseSettings): Database = Database(
            HikariDataSource(
                HikariConfig().apply {
                    jdbcUrl = settings.jdbcUrl
                    settings.username?.let { username = it }
                    settings.password?.let { password = it }
                    // A connection the network dropped silently fails a read after five minutes instead of blocking
                    // its thread forever; keepalive lets the OS notice dead peers on idle connections. A value in the
                    // connection string's own query wins over these.
                    addDataSourceProperty("socketTimeout", "300")
                    addDataSourceProperty("tcpKeepAlive", "true")
                    maximumPoolSize = MAX_POOL_SIZE
                    minimumIdle = 4
                    poolName = "modular-monolith"
                },
            ),
        )
    }
}
