package com.sbkubric.robby.lab

import com.sbkubric.robby.applets.module.ChannelLife
import com.sbkubric.robby.core.module.ModuleRecord
import com.sbkubric.robby.core.module.ModuleWireException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** What the stand needs of a `BluetoothSocket`; [ChannelLife.open] tells when it may be closed. [input] throws until then. */
internal interface LabSocket : AutoCloseable {
    val input: InputStream
    val output: OutputStream
    fun connect()
}

/** [LabPort] over blocking streams: per channel one thread reads and one writes; neither waits for the engine. */
internal class LabStreams(
    private val clock: () -> Long, private val socket: () -> LabSocket, private val prepareThread: () -> Unit = {},
) : LabPort {
    private val inbox = LinkedBlockingQueue<LabEvent>()
    // The engine's thread only.
    private var current: Channel? = null
    private var last: ChannelLife? = null

    override fun now(): Long = clock()

    override fun poll(until: Long): LabEvent? {
        val wait = until - clock()
        return if (wait <= 0) inbox.poll() else inbox.poll(wait, TimeUnit.MILLISECONDS)
    }

    override fun wake() {
        inbox.add(LabEvent.Wake)
    }

    override fun open(channel: Int) {
        current?.close()
        val previous = last
        current = Channel(channel).also {
            last = it.life
            it.start(previous)
        }
    }

    override fun send(record: ModuleRecord) {
        // The engine keeps one record in work, so there is always room; a closed channel just forgets it.
        current?.outgoing?.offer(record)
    }

    override fun close() {
        current?.close()
        current = null
    }

    /** After [close]: returns when the module's only channel is free for someone else, if ever. */
    fun awaitClosed() {
        last?.awaitTransportClosed()
    }

    private inner class Channel(private val id: Int) {
        val life = ChannelLife()
        val outgoing = ArrayBlockingQueue<ModuleRecord>(1)
        private val over = AtomicBoolean()
        @Volatile private var writer: Thread? = null

        fun start(previous: ChannelLife?) {
            thread(isDaemon = true, name = "Robby lab reader") {
                guarded {
                    previous?.awaitTransportClosed()
                    read()
                }
            }
        }

        /** Closed by the stand: nothing more to report. */
        fun close() {
            over.set(true)
            release()
        }

        private fun read() {
            val connection = socket()
            if (!life.open(connection::close, probe = { connection.input.available() }, connect = connection::connect)) return
            if (over.get()) return
            inbox.add(LabEvent.Opened(id))
            writer = thread(isDaemon = true, name = "Robby lab writer") { guarded { write(connection.output) } }
            val input = connection.input.buffered()
            while (!over.get()) {
                val record = LabWire.INCOMING.read(input) ?: return
                if (!over.get()) inbox.add(LabEvent.Received(id, record, clock()))
            }
        }

        private fun write(output: OutputStream) {
            while (!over.get()) {
                val record = outgoing.take()
                val from = clock()
                LabWire.OUTGOING.write(output, record)
                if (!over.get()) inbox.add(LabEvent.Written(id, clock() - from))
            }
        }

        /** Whichever thread ends first ends the channel and reports it once. */
        private fun guarded(work: () -> Unit) {
            var badRecord = false
            try {
                prepareThread()
                work()
            } catch (_: ModuleWireException) {
                badRecord = true
            } catch (_: IOException) {
                // Disconnected. No addresses or system messages in logs.
            } catch (_: InterruptedException) {
                // Closed.
            } catch (_: RuntimeException) {
                // A withdrawn permission or a removed device.
            } finally {
                if (over.compareAndSet(false, true)) inbox.add(LabEvent.Lost(id, clock(), badRecord))
                release()
            }
        }

        private fun release() {
            life.closeTransport()
            writer?.interrupt()
        }
    }
}
