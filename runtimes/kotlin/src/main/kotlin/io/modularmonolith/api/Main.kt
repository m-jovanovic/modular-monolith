package io.modularmonolith.api

import io.modularmonolith.common.AppConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import kotlin.system.exitProcess

fun main() {
    val log = LoggerFactory.getLogger("io.modularmonolith.api.Main")
    try {
        val host = ApiHost(AppConfig(System.getenv()))
        // The hook runs on SIGTERM; the JVM exits when it returns.
        Runtime.getRuntime().addShutdownHook(
            Thread {
                log.info("Shutting down.")
                runBlocking { host.stop() }
            },
        )
        runBlocking {
            host.start()
            CompletableDeferred<Unit>().await()
        }
    } catch (e: Exception) {
        log.error("The application could not start.", e)
        exitProcess(1)
    }
}
