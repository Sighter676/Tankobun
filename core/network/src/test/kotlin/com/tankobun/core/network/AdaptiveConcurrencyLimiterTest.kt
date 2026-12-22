package com.tankobun.core.network

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveConcurrencyLimiterTest {
    @Test
    fun growsAfterCleanResponsesAndHalvesOnRateLimit() = runTest {
        val limiter = AdaptiveConcurrencyLimiter(
            initialConcurrency = 2,
            maxConcurrency = 4,
            successesToIncrease = 2,
        )

        assertEquals(2, limiter.currentLimit())
        limiter.recordResponse(200)
        assertEquals(2, limiter.currentLimit())
        limiter.recordResponse(200)
        assertEquals(3, limiter.currentLimit())
        limiter.recordResponse(429)
        assertEquals(1, limiter.currentLimit())

        repeat(10) { limiter.recordResponse(200) }
        assertEquals(4, limiter.currentLimit())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun increasingLimitWakesQueuedRequest() = runTest {
        val limiter = AdaptiveConcurrencyLimiter(
            initialConcurrency = 1,
            maxConcurrency = 2,
            successesToIncrease = 1,
        )
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        var secondStarted = false

        val first = launch {
            limiter.withPermit {
                firstStarted.complete(Unit)
                releaseFirst.await()
            }
        }
        firstStarted.await()
        val second = launch {
            limiter.withPermit { secondStarted = true }
        }
        runCurrent()
        assertFalse(secondStarted)

        limiter.recordResponse(200)
        runCurrent()
        assertTrue(secondStarted)

        releaseFirst.complete(Unit)
        first.join()
        second.join()
    }

    @Test
    fun neverExceedsMaximumConcurrency() = runTest {
        val limiter = AdaptiveConcurrencyLimiter(
            initialConcurrency = 2,
            maxConcurrency = 4,
            successesToIncrease = 1,
        )
        var active = 0
        var maximumActive = 0

        (1..24).map {
            async {
                limiter.withPermit {
                    active++
                    maximumActive = maxOf(maximumActive, active)
                    limiter.recordResponse(200)
                    kotlinx.coroutines.yield()
                    active--
                }
            }
        }.awaitAll()

        assertTrue(maximumActive <= 4)
        assertEquals(4, limiter.currentLimit())
    }
}
