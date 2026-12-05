package com.dashphone.app.bluetooth

import kotlin.math.min
import kotlin.math.pow

data class ReconnectPolicy(
    val initialDelayMillis: Long = 1_000,
    val maximumDelayMillis: Long = 30_000,
    val multiplier: Double = 2.0,
) {
    init {
        require(initialDelayMillis >= 0)
        require(maximumDelayMillis >= initialDelayMillis)
        require(multiplier >= 1.0)
    }

    /** Attempt is one-based. */
    fun delayForAttempt(attempt: Int): Long {
        require(attempt > 0)
        val value = initialDelayMillis.toDouble() * multiplier.pow((attempt - 1).toDouble())
        return min(value, maximumDelayMillis.toDouble()).toLong()
    }
}
