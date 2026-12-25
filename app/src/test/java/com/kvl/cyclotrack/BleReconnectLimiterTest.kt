package com.kvl.cyclotrack

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BleReconnectLimiterTest {
    @Test
    fun repeatedDisconnectCallbacksAreLimitedWithoutPostponingNextRetry() {
        val limiter = BleReconnectLimiter()
        assertTrue(limiter.allow("radar", 1_000))
        for (time in 1_001L..30_999L) assertFalse(limiter.allow("radar", time))
        assertTrue(limiter.allow("radar", 31_000))
    }

    @Test
    fun unavailableRadarDoesNotPreventHeartRateSensorConnecting() {
        val limiter = BleReconnectLimiter()
        assertTrue(limiter.allow("radar", 0))
        assertFalse(limiter.allow("radar", 1_000))
        assertTrue(limiter.allow("heartRate", 1_000))
    }

    @Test
    fun newSessionCanConnectImmediately() {
        val limiter = BleReconnectLimiter()
        assertTrue(limiter.allow("radar", 0))
        limiter.clear()
        assertTrue(limiter.allow("radar", 1_000))
    }
}
