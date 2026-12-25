package com.kvl.cyclotrack

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class BleOperationQueueTest {
    @Test
    fun commandsRemainOrderedWhileAnOperationSuspends() = runTest {
        val events = mutableListOf<String>()
        val queue = BleOperationQueue(backgroundScope, StandardTestDispatcher(testScheduler)) {
            throw AssertionError(it)
        }
        queue.submit {
            events.add("connect")
            delay(1_000)
            events.add("connected")
        }
        queue.submit { events.add("disconnect") }
        runCurrent()
        assertEquals(listOf("connect"), events)
        testScheduler.advanceTimeBy(1_000)
        runCurrent()
        assertEquals(listOf("connect", "connected", "disconnect"), events)
    }

    @Test
    fun failedBluetoothCallDoesNotDiscardLaterCommands() = runTest {
        val failures = mutableListOf<Exception>()
        val events = mutableListOf<String>()
        val queue = BleOperationQueue(backgroundScope, StandardTestDispatcher(testScheduler)) {
            failures.add(it)
        }
        queue.submit { throw IllegalStateException("Bluetooth service unavailable") }
        queue.submit { events.add("cleanup") }
        runCurrent()
        assertEquals(1, failures.size)
        assertEquals(listOf("cleanup"), events)
    }

    @Test
    fun blockedBluetoothCallDoesNotBlockCallerAndCleanupWaitsItsTurn() {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { dispatcher ->
            val scope = CoroutineScope(SupervisorJob() + dispatcher)
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            val cleanedUp = CountDownLatch(1)
            val queue = BleOperationQueue(scope, dispatcher) { throw AssertionError(it) }
            try {
                queue.submit {
                    started.countDown()
                    release.await(5, TimeUnit.SECONDS)
                }
                assertTrue(started.await(5, TimeUnit.SECONDS))
                // submit must return even while the simulated Bluetooth binder is blocked.
                queue.submit { cleanedUp.countDown() }
                assertEquals(1L, cleanedUp.count)
                release.countDown()
                assertTrue(cleanedUp.await(5, TimeUnit.SECONDS))
            } finally {
                release.countDown()
                scope.cancel()
            }
        }
    }

    @Test
    fun cancelledScopeDoesNotReconnectLater() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val events = mutableListOf<String>()
        val queue = BleOperationQueue(scope, StandardTestDispatcher(testScheduler)) {
            throw AssertionError(it)
        }
        scope.cancel()
        queue.submit { events.add("connect") }
        advanceUntilIdle()
        assertTrue(events.isEmpty())
    }
}
