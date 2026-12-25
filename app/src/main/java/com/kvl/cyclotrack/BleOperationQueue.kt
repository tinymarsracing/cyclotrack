package com.kvl.cyclotrack

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

// Bluetooth binder calls can block. Keep them off Main and preserve lifecycle command order.
internal class BleOperationQueue(
    scope: CoroutineScope,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    onFailure: (Exception) -> Unit,
) {
    private val operations = Channel<suspend () -> Unit>(Channel.UNLIMITED)

    init {
        val worker = scope.launch(dispatcher) {
            for (operation in operations) {
                try {
                    operation()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    onFailure(e)
                }
            }
        }
        worker.invokeOnCompletion { operations.cancel() }
    }

    fun submit(operation: suspend () -> Unit) {
        operations.trySend(operation)
    }
}

internal class BleReconnectLimiter(private val intervalMs: Long = 30_000L) {
    private val lastAttempts = mutableMapOf<String, Long>()

    fun allow(address: String, elapsedMs: Long): Boolean {
        val previous = lastAttempts[address]
        if (previous != null && elapsedMs >= previous && elapsedMs - previous < intervalMs) {
            return false
        }
        lastAttempts[address] = elapsedMs
        return true
    }

    fun clear() = lastAttempts.clear()
}
