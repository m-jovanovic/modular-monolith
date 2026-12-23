package io.modularmonolith.common.web

import io.modularmonolith.common.RateLimitSettings
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** A fixed window of permits per client. Login and registration share one, which slows password guessing. */
class RateLimiter(private val settings: RateLimitSettings, timeSource: TimeSource = TimeSource.Monotonic) {
    private class Window(val start: Duration, val count: Int)

    private val origin = timeSource.markNow()
    private val windows = ConcurrentHashMap<String, Window>()

    /** Takes a permit. Null when there was one, otherwise the whole seconds until the window ends. */
    fun secondsUntilAllowed(client: String): Long? {
        val now = origin.elapsedNow()
        if (windows.size > MAX_IDLE_WINDOWS) {
            windows.values.removeIf { it.hasEnded(now) }
        }
        val window = windows.compute(client) { _, current ->
            if (current == null || current.hasEnded(now)) Window(now, 1) else Window(current.start, current.count + 1)
        }
        if (window == null || window.count <= settings.permits) return null
        val remaining = settings.window - (now - window.start)
        return (remaining + 1.seconds - 1.nanoseconds).inWholeSeconds.coerceAtLeast(1)
    }

    private fun Window.hasEnded(now: Duration) = now - start >= settings.window

    private companion object {
        const val MAX_IDLE_WINDOWS = 10_000
    }
}
