package com.tankobun.core.network

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.ArrayDeque

/**
 * A per-source concurrency gate that grows after sustained success and backs
 * off quickly when a source starts rate-limiting or failing.
 *
 * Requests already in flight are allowed to finish after a reduction; only
 * queued and subsequent requests are affected.
 */
class AdaptiveConcurrencyLimiter(
    private val minConcurrency: Int = 1,
    initialConcurrency: Int = 3,
    private val maxConcurrency: Int = 8,
    private val successesToIncrease: Int = 12,
) {
    private val mutex = Mutex()
    private val waiters = ArrayDeque<CompletableDeferred<Unit>>()
    private var concurrency = initialConcurrency
    private var activeRequests = 0
    private var consecutiveSuccesses = 0

    init {
        require(minConcurrency >= 1) { "minConcurrency must be at least 1" }
        require(maxConcurrency >= minConcurrency) { "maxConcurrency must be >= minConcurrency" }
        require(initialConcurrency in minConcurrency..maxConcurrency) {
            "initialConcurrency must be between minConcurrency and maxConcurrency"
        }
        require(successesToIncrease >= 1) { "successesToIncrease must be at least 1" }
    }

    suspend fun <T> withPermit(block: suspend () -> T): T {
        acquire()
        try {
            return block()
        } finally {
            release()
        }
    }

    /** 429 and server errors halve the limit; clean responses grow it slowly. */
    suspend fun recordResponse(statusCode: Int) {
        mutex.withLock {
            when {
                statusCode == 408 || statusCode == 425 || statusCode == 429 || statusCode in 500..599 -> {
                    concurrency = (concurrency / 2).coerceAtLeast(minConcurrency)
                    consecutiveSuccesses = 0
                    drainWaiters()
                }
                statusCode in 200..299 -> {
                    consecutiveSuccesses++
                    if (consecutiveSuccesses >= successesToIncrease) {
                        concurrency = (concurrency + 1).coerceAtMost(maxConcurrency)
                        consecutiveSuccesses = 0
                        drainWaiters()
                    }
                }
                else -> consecutiveSuccesses = 0
            }
        }
    }

    suspend fun currentLimit(): Int = mutex.withLock { concurrency }

    private suspend fun acquire() {
        val waiter = mutex.withLock {
            if (activeRequests < concurrency) {
                activeRequests++
                null
            } else {
                CompletableDeferred<Unit>().also(waiters::addLast)
            }
        } ?: return

        try {
            waiter.await()
        } catch (error: CancellationException) {
            mutex.withLock {
                // A queued waiter owns no permit. If it was already dispatched,
                // return its reserved permit when cancellation wins the race.
                if (!waiters.remove(waiter)) {
                    activeRequests = (activeRequests - 1).coerceAtLeast(0)
                    drainWaiters()
                }
            }
            throw error
        }
    }

    private suspend fun release() {
        mutex.withLock {
            activeRequests = (activeRequests - 1).coerceAtLeast(0)
            drainWaiters()
        }
    }

    /** Must be called while holding [mutex]. */
    private fun drainWaiters() {
        while (activeRequests < concurrency && waiters.isNotEmpty()) {
            val waiter = waiters.removeFirst()
            if (!waiter.isActive) continue
            activeRequests++
            if (!waiter.complete(Unit)) activeRequests--
        }
    }
}
