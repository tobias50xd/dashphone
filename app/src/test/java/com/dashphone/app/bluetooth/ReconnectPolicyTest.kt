package com.dashphone.app.bluetooth

import org.junit.Assert.assertEquals
import org.junit.Test

class ReconnectPolicyTest {
    @Test
    fun `uses capped exponential backoff`() {
        val policy = ReconnectPolicy(
            initialDelayMillis = 100,
            maximumDelayMillis = 500,
            multiplier = 2.0,
        )

        assertEquals(100L, policy.delayForAttempt(1))
        assertEquals(200L, policy.delayForAttempt(2))
        assertEquals(400L, policy.delayForAttempt(3))
        assertEquals(500L, policy.delayForAttempt(4))
        assertEquals(500L, policy.delayForAttempt(10))
    }
}
