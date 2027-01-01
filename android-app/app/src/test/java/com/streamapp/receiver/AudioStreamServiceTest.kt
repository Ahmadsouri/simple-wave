package com.streamapp.receiver

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.SocketException
import java.net.SocketTimeoutException

class AudioStreamServiceTest {
    @Test
    fun reconnectDelayUsesBoundedExponentialBackoff() {
        assertEquals(500L, AudioStreamService.reconnectDelayMs(1))
        assertEquals(1_000L, AudioStreamService.reconnectDelayMs(2))
        assertEquals(8_000L, AudioStreamService.reconnectDelayMs(5))
        assertEquals(10_000L, AudioStreamService.reconnectDelayMs(6))
        assertEquals(10_000L, AudioStreamService.reconnectDelayMs(100))
    }

    @Test
    fun retriesNetworkFailureOnlyAfterTheStreamHasConnected() {
        assertFalse(AudioStreamService.isRetryableDisconnect(SocketException(), false))
        assertTrue(AudioStreamService.isRetryableDisconnect(SocketException(), true))
        assertTrue(AudioStreamService.isRetryableDisconnect(SocketTimeoutException(), true))
        assertFalse(AudioStreamService.isRetryableDisconnect(IllegalStateException(), true))
    }
}
