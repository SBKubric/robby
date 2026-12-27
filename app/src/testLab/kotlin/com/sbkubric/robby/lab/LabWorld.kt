package com.sbkubric.robby.lab

import com.sbkubric.robby.core.module.ModuleRecord
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.PriorityQueue

/** Phone and module joined by two byte streams under one manual clock. Nothing sleeps and nothing runs in parallel. */
internal class LabWorld(start: Long = 5_000_000L) : LabPort {
    private class Timer(val at: Long, val order: Long, val action: () -> Unit)

    private var time = start
    private var order = 0L
    private val agenda = PriorityQueue(compareBy<Timer>({ it.at }, { it.order }))
    private val inbox = ArrayDeque<LabEvent>()
    private var channel = 0 // 0 while closed.
    private var opening = 0
    private var lastToModule = 0L
    private var lastToPhone = 0L

    var latency = 10L
    var phoneWriteMs: (Long) -> Long = { 1 }
    var moduleWriteMs: (Long) -> Long = { 1 }
    /** Nothing is delivered inside this range of times; it all arrives at its end, in order. */
    var stall: LongRange = LongRange.EMPTY
    /** How late a wait of the engine ends, like a loaded phone's scheduler. */
    var oversleep: (Long) -> Long = { 0 }
    /** By the number of the attempt, from 1. */
    var openFails: (Int) -> Boolean = { false }
    var openTakes: (Int) -> Long = { 300 }
    val openedAt = mutableListOf<Long>()

    val module = FakeModule(object : FakeModule.Host {
        override fun now() = time
        override fun after(millis: Long, action: () -> Unit) = at(time + millis, action)
        override fun write(bytes: ByteArray, done: () -> Unit) {
            val mine = channel
            if (mine == 0) return
            val written = time + moduleWriteMs(time)
            at(written, done)
            lastToPhone = arrival(maxOf(written, time + latency), lastToPhone)
            at(lastToPhone) {
                if (mine != channel) return@at
                val stream = ByteArrayInputStream(bytes)
                while (stream.available() > 0) inbox += LabEvent.Received(mine, LabWire.INCOMING.read(stream)!!, time)
            }
        }
        override fun closeChannel() = breakLink()
    })

    fun at(moment: Long, action: () -> Unit) {
        agenda += Timer(maxOf(moment, time), order++, action)
    }

    fun breakLink() {
        if (channel == 0) return
        inbox += LabEvent.Lost(channel, time, badRecord = false)
        channel = 0
        module.disconnected()
    }

    override fun now() = time

    override fun poll(until: Long): LabEvent? {
        val entered = time
        while (true) {
            inbox.removeFirstOrNull()?.let { return it }
            val next = agenda.peek()
            if (next == null || next.at > until) {
                if (until > entered) {
                    val wake = until + oversleep(until)
                    // Whatever happens while the engine sleeps on stays in its inbox.
                    while (agenda.isNotEmpty() && agenda.peek()!!.at <= wake) step()
                    time = wake
                }
                return null
            }
            step()
        }
    }

    private fun step() {
        val timer = agenda.poll()!!
        time = maxOf(time, timer.at)
        timer.action()
    }

    override fun open(channel: Int) {
        check(this.channel == 0) { "The previous channel is still open" }
        openedAt += time
        val attempt = ++opening
        at(time + openTakes(openedAt.size)) {
            if (attempt != opening) return@at
            if (openFails(openedAt.size)) {
                inbox += LabEvent.Lost(channel, time, badRecord = false)
            } else {
                this.channel = channel
                lastToModule = 0
                lastToPhone = 0
                inbox += LabEvent.Opened(channel)
                module.connected()
            }
        }
    }

    override fun send(record: ModuleRecord) {
        val mine = channel
        if (mine == 0) return
        val bytes = ByteArrayOutputStream().also { LabWire.OUTGOING.write(it, record) }.toByteArray()
        val took = phoneWriteMs(time)
        val written = time + took
        at(written) { if (mine == channel) inbox += LabEvent.Written(mine, took) }
        lastToModule = arrival(maxOf(written, time + latency), lastToModule)
        at(lastToModule) { if (mine == channel) module.onBytes(bytes) }
    }

    override fun wake() {
        inbox += LabEvent.Wake
    }

    override fun close() {
        opening++
        if (channel == 0) return
        channel = 0
        module.disconnected()
    }

    private fun arrival(earliest: Long, previous: Long): Long =
        maxOf(previous, if (earliest in stall) stall.last + 1 else earliest)
}
