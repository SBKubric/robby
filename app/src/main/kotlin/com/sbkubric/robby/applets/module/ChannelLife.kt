package com.sbkubric.robby.applets.module

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * One attempt to reach the module. Any call into Android may hang in it for ever, so the end of its transport and the end
 * of its thread are two things. The next channel needs only the first one, for a stopped attempt can neither open a
 * transport nor use one, and a silent one is not heard either.
 */
internal class ChannelLife(
    /** Once, as soon as the transport is closed, whatever has become of the attempt's own thread. It may take its time. */
    private val onTransportClosed: () -> Unit = {},
) {
    enum class End {
        /** The transport is closed, and the thread has said its last word and ended. */
        OVER,
        WAIT,
        /** The transport is closed; the thread is stuck, and nobody listens to it any more. */
        ABANDONED,
        /** The transport is still connecting, does not close, or closing it has failed: there must be no other channel. */
        STUCK,
    }

    private val ended = CountDownLatch(1)
    private val closed = CountDownLatch(1)
    private class Transport(val close: () -> Unit, val probe: () -> Unit) {
        val settled = CountDownLatch(1) // connect() has returned or thrown.
        @Volatile var connected = false
    }
    private var transport: Transport? = null
    private var closing = false
    private var finishingSince: Long? = null // Of the only caller of finish().

    @Volatile var stopped = false
        private set
    @Volatile private var silent = false

    val transportClosed: Boolean get() = closed.count == 0L
    val over: Boolean get() = ended.count == 0L && transportClosed

    fun run(work: () -> Unit, release: () -> Unit, notice: () -> Unit) {
        try {
            work()
        } finally {
            try {
                release()
            } finally {
                try {
                    report(notice)
                } finally {
                    ended.countDown()
                }
            }
        }
    }

    /** Whatever the attempt tells the bridge goes through here. */
    fun report(action: () -> Unit) { if (!silent) action() }

    @Synchronized
    fun stop() { stopped = true }

    /**
     * Connects. False: stopped, and nothing has been connected.
     *
     * `BluetoothSocket.close()` during `connect()` is not always the end of it. While `connect()` waits for the Bluetooth
     * service, `close()` finds nothing to close; the descriptor comes afterwards, `connect()` throws and leaves it open,
     * and any further `close()` does nothing. So [close] is not called until [connect] has ended or [probe], which throws
     * as long as the socket has no streams, shows that there is something to close.
     */
    fun open(close: () -> Unit, probe: () -> Unit, connect: () -> Unit): Boolean {
        val next = synchronized(this) {
            if (stopped) return false
            Transport(close, probe).also { transport = it }
        }
        try {
            connect()
            next.connected = true
        } finally {
            next.settled.countDown()
        }
        return true
    }

    /** Stops the attempt and does not wait: closing takes a thread of its own, since it may hang like everything else. */
    fun closeTransport() {
        val last = synchronized(this) {
            stopped = true
            if (closing) return
            closing = true
            transport
        }
        if (last == null) {
            closed.countDown()
            return onTransportClosed()
        }
        thread(isDaemon = true, name = "Robby module close") {
            try {
                while (last.settled.count > 0 && runCatching(last.probe).isFailure) {
                    last.settled.await(PROBE_MS, TimeUnit.MILLISECONDS)
                }
                val interrupted = last.settled.count > 0
                last.close()
                last.settled.await()
                if (interrupted && last.connected) last.close()
                closed.countDown()
                onTransportClosed()
            } catch (_: Exception) {
                // Nobody knows what is still open. A second close() may return at once and prove nothing.
            }
        }
    }

    /** For a thread that may be spent on it. Nothing of this attempt will be heard after the return. */
    fun awaitTransportClosed() {
        closeTransport()
        closed.await()
        silent = true
    }

    /** Call it again and again, from one thread, for an attempt that has to end. */
    fun finish(now: Long, limitMillis: Long): End {
        closeTransport()
        val since = finishingSince ?: now.also { finishingSince = it }
        return when {
            over -> End.OVER
            now - since < limitMillis -> End.WAIT
            transportClosed -> End.ABANDONED.also { silent = true }
            else -> End.STUCK
        }
    }

    private companion object {
        const val PROBE_MS = 100L
    }
}

/** Gives the module's only channel back. Closing may hang inside Android, so whoever waits has a limit and an answer. */
internal class ChannelRelease(private val limitMillis: Long) {
    private val free = MutableStateFlow(false)

    /** The channel is really free. It may become so long after [await] has given up. */
    val done: StateFlow<Boolean> = free.asStateFlow()

    /**
     * On a thread that may be spent on it: returns when the transport is closed, if ever. [cleanUp] is whatever else is
     * left to be closed; it may hang as well, but the channel does not depend on it.
     */
    fun run(life: ChannelLife?, cleanUp: () -> Unit) {
        thread(isDaemon = true, name = "Robby module profile close") { cleanUp() }
        life?.awaitTransportClosed()
        free.value = true
    }

    /** False: not free in time. The limit counts from this call, whatever [run] is busy with. */
    suspend fun await(): Boolean = withTimeoutOrNull(limitMillis) { free.first { it } } != null
}
