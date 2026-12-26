package com.th0rgal.razrairdrop

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The phone in AirDrop mode, for as long as somebody has a lease.
 *
 * `airdropctl hold` keeps it there until its input closes, which also happens
 * when the app dies. There is one for everybody. It stays a moment longer than
 * the last lease, in case another one follows right away.
 */
object AirDropRadio {
    private const val LINGER_MS = 1_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private var leases = 0
    private var hold: Hold? = null
    private var letGo: Job? = null

    internal class Hold {
        private val process: Deferred<Process?> =
            scope.async { runCatching { AirDropController.start("hold") }.getOrNull() }

        val state: Deferred<AirDropState> = scope.async {
            val line = runCatching { process.await()?.inputStream?.bufferedReader()?.readLine() }.getOrNull()
            AirDropController.parseHoldState(started = process.await() != null, line = line)
        }

        @OptIn(ExperimentalCoroutinesApi::class)
        val alive: Boolean
            get() = !process.isCompleted || process.getCompleted()?.isAlive == true

        fun close() {
            scope.launch { runCatching { process.await()?.outputStream?.close() } }
        }
    }

    class Lease internal constructor(private val hold: Hold) : AutoCloseable {
        private val closed = AtomicBoolean()

        /** Once the phone is in AirDrop mode, or couldn't get there. */
        suspend fun state(): AirDropState = hold.state.await()

        override fun close() {
            if (closed.compareAndSet(false, true)) release()
        }
    }

    fun lease(): Lease = synchronized(lock) {
        leases++
        letGo?.cancel()
        Lease(hold?.takeIf { it.alive } ?: Hold().also { hold = it })
    }

    private fun release() = synchronized(lock) {
        leases--
        if (leases == 0) {
            letGo = scope.launch {
                delay(LINGER_MS)
                synchronized(lock) {
                    if (leases == 0) {
                        hold?.close()
                        hold = null
                    }
                }
            }
        }
    }
}
