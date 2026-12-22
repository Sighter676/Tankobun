package com.tankobun.core.network

import kotlinx.coroutines.delay
import okhttp3.Headers
import kotlin.math.ceil
import kotlin.math.max

class RespectfulRateLimiter(
    private val minSpacingMillis: Long,
    private val timeSource: TimeSource = SystemTimeSource,
    private val serverRateLimitWindowMillis: Long? = null,
    private val targetUtilization: Double = DEFAULT_TARGET_UTILIZATION,
) {
    private val lock = Any()
    private var nextAllowedAtMillis: Long = 0L
    private var serverSpacingMillis: Long = minSpacingMillis
    private var adaptiveSpacingMillis: Long = minSpacingMillis
    private var successfulResponsesSinceBackoff: Int = 0

    init {
        require(minSpacingMillis >= 0L) { "minSpacingMillis must not be negative" }
        require(targetUtilization > 0.0 && targetUtilization <= 1.0) {
            "targetUtilization must be in (0, 1]"
        }
    }

    suspend fun awaitTurn() {
        while (true) {
            val waitMillis = synchronized(lock) {
                val now = timeSource.nowMillis()
                if (now >= nextAllowedAtMillis) {
                    nextAllowedAtMillis = saturatedAddMillis(now, max(serverSpacingMillis, adaptiveSpacingMillis))
                    NO_WAIT_REQUIRED
                } else {
                    nextAllowedAtMillis - now
                }
            }

            if (waitMillis == NO_WAIT_REQUIRED) return
            delay(waitMillis)
        }
    }

    fun recordResponse(headers: Headers, statusCode: Int) {
        synchronized(lock) {
            val now = timeSource.nowMillis()
            updateSpacingFromServerLimit(headers, now)
            updateAdaptiveSpacing(statusCode)

            serverBackoffMillis(headers, statusCode, now)?.let { delay ->
                nextAllowedAtMillis = max(nextAllowedAtMillis, saturatedAddMillis(now, delay))
            }
        }
    }

    suspend fun <T> run(block: suspend () -> T): T {
        awaitTurn()
        return block()
    }

    private fun updateSpacingFromServerLimit(headers: Headers, nowMillis: Long) {
        val windowMillis = serverRateLimitWindowMillis ?: return
        val limit = headers["X-RateLimit-Limit"]?.toLongOrNull()?.takeIf { it > 0L } ?: return
        val limitSpacing = ceil(windowMillis / (limit * targetUtilization))
            .toLong()
            .coerceAtLeast(1L)
        val remaining = headers["X-RateLimit-Remaining"]?.toLongOrNull()?.takeIf { it > 0L }
        val resetAtMillis = headers["X-RateLimit-Reset"]?.trim()?.let(::secondsToMillis)
        val remainingBudgetSpacing = if (remaining != null && resetAtMillis != null && resetAtMillis > nowMillis) {
            ceil((resetAtMillis - nowMillis) / (remaining * targetUtilization))
                .toLong()
                .coerceAtLeast(1L)
        } else {
            0L
        }
        // Treat an advertised server quota as a hard floor beneath adaptive backoff.
        serverSpacingMillis = max(minSpacingMillis, max(limitSpacing, remainingBudgetSpacing))
    }

    /** Called when a transport fails before an HTTP response can be inspected. */
    fun recordTransientFailure() {
        synchronized(lock) {
            updateAdaptiveSpacing(503)
        }
    }

    private fun updateAdaptiveSpacing(statusCode: Int) {
        when {
            statusCode == 408 || statusCode == 425 || statusCode == 429 || statusCode in 500..599 -> {
                val maximum = max(minSpacingMillis, MAX_ADAPTIVE_SPACING_MILLIS)
                adaptiveSpacingMillis = (max(adaptiveSpacingMillis, minSpacingMillis) * 2L)
                    .coerceAtMost(maximum)
                successfulResponsesSinceBackoff = 0
            }
            statusCode in 200..299 -> {
                if (adaptiveSpacingMillis > minSpacingMillis) {
                    successfulResponsesSinceBackoff++
                    if (successfulResponsesSinceBackoff >= SUCCESSFUL_RESPONSES_TO_RECOVER) {
                        adaptiveSpacingMillis = max(minSpacingMillis, adaptiveSpacingMillis / 2L)
                        successfulResponsesSinceBackoff = 0
                    }
                } else {
                    successfulResponsesSinceBackoff = 0
                }
            }
            else -> successfulResponsesSinceBackoff = 0
        }
    }

    private companion object {
        const val DEFAULT_TARGET_UTILIZATION = 0.9
        const val NO_WAIT_REQUIRED = -1L
        const val MAX_ADAPTIVE_SPACING_MILLIS = 5_000L
        const val SUCCESSFUL_RESPONSES_TO_RECOVER = 8
    }
}
