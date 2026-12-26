package io.modularmonolith.common

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Call first in a `catch` that handles every exception. It rethrows while this coroutine is being cancelled, so
 * shutdown is never mistaken for a failure. A timeout inside the failed work is also a [CancellationException], but
 * this coroutine is still active then and the timeout is handled like any other error.
 */
suspend fun Exception.rethrowIfCancelled() {
    if (this is CancellationException) {
        currentCoroutineContext().ensureActive()
    }
}
