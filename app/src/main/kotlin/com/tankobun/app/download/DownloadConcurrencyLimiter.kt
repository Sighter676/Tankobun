package com.tankobun.app.download

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * A resizable, cancellable permit limiter for chapter workers.
 *
 * Lowering the limit does not interrupt running downloads; new workers wait until
 * the active count falls below the selected maximum.
 */
internal class DownloadConcurrencyLimiter(initialLimit: Int) {
    private val mutex = Mutex()
    private val changeVersion = MutableStateFlow(0L)
    private var activeCount = 0
    private var maximum = initialLimit.coerceIn(MIN_LIMIT, MAX_LIMIT)

    suspend fun updateLimit(value: Int) {
        mutex.withLock {
            maximum = value.coerceIn(MIN_LIMIT, MAX_LIMIT)
        }
        changeVersion.update { it + 1L }
    }

    suspend fun <T> withPermit(block: suspend () -> T): T {
        acquire()
        try {
            return block()
        } finally {
            mutex.withLock {
                activeCount = (activeCount - 1).coerceAtLeast(0)
            }
            changeVersion.update { it + 1L }
        }
    }

    private suspend fun acquire() {
        while (true) {
            // Capture the version before checking under the mutex to avoid missing
            // a release/update signal between the check and suspension.
            val observedVersion = changeVersion.value
            val acquired = mutex.withLock {
                if (activeCount < maximum) {
                    activeCount += 1
                    true
                } else {
                    false
                }
            }
            if (acquired) return
            changeVersion.first { it != observedVersion }
        }
    }

    private companion object {
        const val MIN_LIMIT = 1
        const val MAX_LIMIT = 4
    }
}
