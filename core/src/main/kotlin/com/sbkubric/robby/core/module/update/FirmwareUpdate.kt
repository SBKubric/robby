package com.sbkubric.robby.core.module.update

import com.sbkubric.robby.core.applet.CallState
import com.sbkubric.robby.core.log.RunStatus
import com.sbkubric.robby.core.module.FirmwareIdentity
import com.sbkubric.robby.core.module.FirmwareImage
import com.sbkubric.robby.core.module.FirmwareRefusal
import com.sbkubric.robby.core.module.FirmwareStatus
import com.sbkubric.robby.core.module.FirmwareStatus.Phase
import com.sbkubric.robby.core.module.FirmwareVersion
import com.sbkubric.robby.core.module.FirmwareWire
import com.sbkubric.robby.core.module.ModuleCompatibility
import com.sbkubric.robby.core.module.ModuleControlType
import com.sbkubric.robby.core.module.RunningFirmware
import com.sbkubric.robby.core.module.refusal

/**
 * Brings the module to the image that the build carries, and shares the line with the bridge meanwhile. One per process: the
 * attempt, its outcome and the failures in a row live here and nowhere else, whatever becomes of channels and bridges.
 *
 * Any thread may call; nothing here waits or does I/O. All times come from one monotonic clock, which only [Channel.received]
 * reads here. The callbacks run under the lock, so they may only hand things over.
 */
class FirmwareUpdate(
    private val compatibility: () -> ModuleCompatibility?,
    /** For the activity log, in order. */
    private val record: (Entry) -> Unit,
    private val changed: (View) -> Unit = {},
    /** Asks for a [tick] at this time: there may be no channel to notice it. */
    private val wakeAt: (Long) -> Unit = {},
) {
    /** What the activity log has to say. Entries with one [attempt] replace each other in one row; null: a row of its own. */
    data class Entry(val attempt: Long?, val status: RunStatus, val text: String)

    data class Unavailable(val name: String, val reason: String)

    /** For the owner. [unavailable]: what the connected module cannot do. */
    data class View(
        val updating: Boolean = false, val unavailable: List<Unavailable> = emptyList(),
        /** The module has been asked for an update and still needs the channel for it. */
        val transferring: Boolean = false,
        val running: RunningFirmware = RunningFirmware.Unknown,
    )

    /** The next record for the module; `fw_begin` only after [Channel.mayBegin]. */
    class Request(val type: ModuleControlType, val body: ByteArray)

    /** For a call that asks for the line. [WAIT]: the module has not said yet whether it begins an update; ask again. */
    enum class Turn { GRANTED, WAIT, SUPPRESSED }

    /** For a call from the phone, which does not wait. [UPDATING]: the module may already have begun an update. */
    enum class Line { GRANTED, BUSY, UPDATING }

    /** Whether the module of a channel can dial. [UNKNOWN]: it has not named its firmware there, or not properly. */
    enum class Dialling { READY, UNKNOWN, OUTDATED }

    private enum class Stage {
        /** `fw_begin` waits for the writer's last check, and any call takes the line away. */
        RESERVED,
        BEGUN, SENDING,
        /** `fw_end` has been handed over: only a new channel can tell what has become of it. */
        VERIFYING,
        /** Has failed; the line is free as soon as its channel is closed, or a little later if nobody says that it is. */
        OVER,
    }

    private class Attempt(
        val number: Long, val id: Long, val channel: Channel, val source: FirmwareIdentity, val image: FirmwareImage, val startedAt: Long,
    ) {
        var stage = Stage.RESERVED
        var ready = false
        var switched = false
        var sent = 0 // Confirmed, or waiting for it.
        var told = 0
        var waiting = true
        /** For the module's answer, or for the phone's next request if none is open: the module waits no longer either. */
        var replyBy = startedAt + REPLY_MS
        var outcomeBy = Long.MAX_VALUE

        fun within(at: Long, limit: Long) { replyBy = minOf(at + limit, startedAt + TRANSFER_MS) }

        /** When to look at it again if nothing is heard of it. Null: nobody waits for it. */
        fun lookAt(): Long? = when (stage) {
            Stage.RESERVED -> null
            Stage.BEGUN, Stage.SENDING -> replyBy
            Stage.VERIFYING -> if (waiting) minOf(replyBy, outcomeBy) else outcomeBy
            Stage.OVER -> channel.closeBy + RELEASE_MS
        }
    }

    /** From the first ringing to the next idle. */
    private class Ringing(var suppressed: String?) { // Why no bridge serves it, whatever ends meanwhile.
        var told = false
    }

    private var image: FirmwareImage? = null
    private var attempt: Attempt? = null
    private var attempts = 0L
    private val failures = mutableMapOf<String, Int>()
    private var restUntil = Long.MIN_VALUE
    private val bridges = mutableSetOf<Long>()
    private var reverse: Long? = null // The one of them that serves a call from the phone.
    private var reverseUntil: Long? = null // Its bridge may be closed or hang, so the end of its time is kept here.
    private var serving = 0
    private var phone = CallState.IDLE
    private var ringing: Ringing? = null
    private val undecided = mutableListOf<Ringing>() // Over before the module has answered `fw_begin`.
    private var legacy: String? = null
    private var unnamed: String? = null // The module whose missing identity has been told.
    private var latest: Channel? = null
    private var chosen: String? = null
    private var running: RunningFirmware = RunningFirmware.Unknown // Of the module [chosen].
    private var view = View()
    private var wake = Long.MAX_VALUE // The earliest tick that has been asked for and has not come.
    private var quietSince: Long? = null // Since when [probe] has seen no sign of a call.
    private val unapplied = mutableMapOf<Channel, Long>() // When the record came that the channel's reader is busy with.

    private inline fun <T> step(action: () -> T): T = synchronized(this) {
        action().also {
            val next = View(attempt?.ready == true, latest?.unavailable().orEmpty(), needsChannel(), running)
            if (next != view) {
                view = next
                changed(next)
            }
            val answers = listOfNotNull(attempt?.lookAt(), attempt?.channel?.lookAt(), latest?.lookAt()).filterNot(::heldBack)
            (answers + listOfNotNull(reverseUntil)).minOrNull()?.takeIf { it < wake }?.let {
                wake = it
                wakeAt(it)
            }
        }
    }

    private fun needsChannel(): Boolean = attempt?.let {
        !it.channel.closed && (it.stage == Stage.BEGUN || it.stage == Stage.SENDING || it.stage == Stage.VERIFYING && it.waiting)
    } == true

    /** The build's image, once it has been read; null: there is none to offer. */
    fun offer(image: FirmwareImage?) = step { this.image = image }

    /** Whether there is a bridge that would take calls. */
    fun serving(on: Boolean) = step { serving += if (on) 1 else -1 }

    // --- Calls -------------------------------------------------------------------------------------------------------

    /** Every state of the phone, before any scenario hears of it. Repetitions change nothing. */
    fun phone(state: CallState) = step {
        phone = state
        if (state != CallState.IDLE) quietSince = null
        if (state != CallState.IDLE && attempt?.stage == Stage.RESERVED) attempt = null
        if (state == CallState.RINGING && ringing == null) {
            ringing = Ringing(SUPPRESSED.takeIf { attempt?.ready == true } ?: REVERSED.takeIf { reverse != null })
        }
        if (state == CallState.IDLE) {
            ringing?.let { if (it.suppressed != null) missed(it) else if (attempt?.stage == Stage.BEGUN) undecided += it }
            ringing = null
        }
    }

    private fun missed(call: Ringing) {
        if (!call.told && serving > 0) record(Entry(null, RunStatus.SKIPPED, call.suppressed ?: SUPPRESSED))
    }

    /** Asks for the line for the bridge attempt [run]. After [Turn.SUPPRESSED] the caller tells the reason in its own row. */
    fun bridge(run: Long): Turn = step {
        val current = attempt
        if (ringing?.suppressed != null || current?.ready == true) {
            ringing?.told = true
            return@step Turn.SUPPRESSED
        }
        if (current != null && current.stage != Stage.RESERVED) return@step Turn.WAIT
        attempt = null
        quietSince = null
        bridges += run
        Turn.GRANTED
    }

    fun bridgeOver(run: Long) = step {
        bridges -= run
        if (reverse == run) {
            reverse = null
            reverseUntil = null
        }
    }

    /** Asks for the line for a call from the phone, at once or not at all. [bridgeOver] gives it back; [owner] is no run's number. */
    fun reserveReverse(owner: Long): Line = step {
        val current = attempt
        when {
            bridges.isNotEmpty() || ringing != null || phone != CallState.IDLE -> Line.BUSY
            current != null && current.stage != Stage.RESERVED -> Line.UPDATING
            else -> {
                attempt = null
                quietSince = null
                bridges += owner
                reverse = owner
                Line.GRANTED
            }
        }
    }

    /** The line is free at this time whatever becomes of its owner, who may still give it back earlier. An earlier limit stays. */
    fun limitReverse(until: Long, owner: Long? = null) = step {
        if (reverse != null && (owner == null || owner == reverse)) reverseUntil = minOf(until, reverseUntil ?: until)
    }

    /** [Channel.dialling] of the present channel. */
    fun dialling(): Dialling = step { latest?.ability() ?: Dialling.UNKNOWN }

    /** Whether the reverse bridge has kept this very call of the phone from the bridge. If so, the caller tells it in its own row. */
    fun missedByReverse(): Boolean = step {
        val call = ringing?.takeIf { it.suppressed == REVERSED } ?: return@step false
        call.told = true
        true
    }

    /**
     * A channel that was opened during a call has no offer in its SETUP, so its module cannot name its firmware. After a second
     * without any sign of a call such a channel is closed, once, for the next one to ask. To be called again and again;
     * [calm] asks Android, so not under the lock, and [reconnect] only hands the closing over.
     */
    fun probe(module: String, now: Long, calm: () -> Boolean, reconnect: () -> Unit): Boolean {
        if (!step { mayProbe(module) }) return false
        if (!calm()) {
            step { quietSince = null }
            return false
        }
        return step {
            if (!mayProbe(module)) return@step false
            val since = quietSince ?: now.also { quietSince = it }
            (now - since >= QUIET_MS).also {
                if (it) {
                    latest?.probed = true
                    reconnect()
                }
            }
        }
    }

    private fun mayProbe(module: String) = latest?.let { it.module == module && it.unasked() } == true && legacy != module &&
        attempt == null && bridges.isEmpty() && ringing == null && phone == CallState.IDLE

    /** Why the connected module's firmware is no good for the bridge. */
    fun bridgeRefusal(): String? = step { compatibility().refusal(ModuleCompatibility.INCOMING_BRIDGE, latest?.version) }

    // --- Channels ----------------------------------------------------------------------------------------------------

    /** A bridge works with this module from now on, connected or not. What another one has named does not count for it. */
    fun chosen(module: String) = step {
        if (chosen != module) running = RunningFirmware.Unknown
        chosen = module
    }

    /**
     * Whether the next channel offers updates in SETUP. [calm]: there is certainly no call. An old module closes such a
     * channel, so it is asked once per headset connection, and never when a call may need the channel.
     */
    fun offers(module: String, calm: () -> Boolean): Boolean {
        val known = step {
            if (legacy != module) legacy = null
            if (awaits(module)) true else if (legacy == module) false else null
        }
        return known ?: calm()
    }

    /** The module has closed a channel with the offer before its `hello`, and the headset has stayed. */
    fun refused(module: String) = step { if (!awaits(module)) legacy = module }

    fun headsetLost(module: String) = step { if (legacy == module) legacy = null }

    /** [View.transferring] of this very moment: every `fw_begin` that has been permitted counts. */
    fun transferring(): Boolean = step { needsChannel() }

    /** [close] ends the channel and its transport for a deadline that has passed, whatever its threads are doing. */
    fun open(module: String, extended: Boolean, now: Long, close: () -> Unit = {}): Channel = step {
        // Nobody can ask the first module any more what it is running.
        attempt?.takeIf { it.stage == Stage.VERIFYING && it.channel.module != module }?.let { fail(it, UNCONFIRMED, now) }
        Channel(module, extended, close).also { latest = it }
    }

    /** The attempt ends in time even if its channel is never heard of again. */
    fun tick(now: Long) = step {
        if (now >= wake) wake = Long.MAX_VALUE
        expire(now)
    }

    private fun awaits(module: String) = attempt?.let { it.stage == Stage.VERIFYING && it.channel.module == module } == true

    /** Something that came before this deadline has not been applied yet, and it may be the very answer. */
    private fun heldBack(deadline: Long) = unapplied.values.any { it < deadline }

    private fun passed(deadline: Long?, now: Long) = deadline != null && now >= deadline && !heldBack(deadline)

    private fun expire(now: Long) {
        reverseUntil?.takeIf { now >= it }?.let {
            bridges -= checkNotNull(reverse)
            reverse = null
            reverseUntil = null
        }
        val current = attempt
        val channels = setOfNotNull(current?.channel, latest)
        channels.forEach { it.expireInfo(now) }
        if (current != null && passed(current.lookAt(), now)) when {
            current.stage == Stage.OVER -> attempt = null
            current.stage == Stage.VERIFYING && now >= current.outcomeBy -> fail(current, UNCONFIRMED, now)
            else -> unclear(current, TIMEOUT, now)
        }
        channels.forEach { it.closeInTime(now) }
    }

    private fun tell(attempt: Attempt, text: String) = record(Entry(attempt.number, RunStatus.DONE, text))

    /** Its channel is good for nothing else either: the next attempt needs a new one. */
    private fun fail(failed: Attempt, text: String, at: Long, closeBy: Long = at) {
        val count = failures.merge(failed.channel.module, 1, Int::plus) ?: 1
        record(Entry(failed.number, RunStatus.FAILED, if (count >= MAX_FAILURES) GAVE_UP else text))
        restUntil = at + REST_MS
        failed.stage = Stage.OVER
        failed.waiting = false
        failed.channel.closeBy(closeBy)
        undecided.clear()
        if (failed.channel.closed) attempt = null
    }

    /** Before `fw_end` this is the end of the attempt. After it only the next channel can tell. Always false. */
    private fun unclear(current: Attempt, reason: String, at: Long): Boolean {
        current.waiting = false
        current.channel.closeBy(at)
        if (current.stage != Stage.VERIFYING) fail(current, interrupted(reason), at)
        return false
    }

    private fun interrupted(reason: String) = "Обновление прошивки модуля прервано: $reason."

    /** One channel of the link. A false answer means: close it now. */
    inner class Channel internal constructor(internal val module: String, val extended: Boolean, private val close: () -> Unit) {
        private var asked = false
        private var answered = false
        private var infoBy = Long.MAX_VALUE
        private var nameless = false // Has not named its firmware in time or has named an impossible one.
        internal var closeBy = Long.MAX_VALUE
            private set
        private var known = false // Both first reports have come.
        internal var version: FirmwareVersion? = null
            private set
        private var running: FirmwareIdentity? = null // Only if it came in time.
        private var lastId = 0L
        private var busy = false
        private var idle = false // As the module has said last.
        internal var probed = false
        internal var closed = false
            private set
        private var closing = false // [close] has been called.
        private var endedAt: Long? = null // The end has come, but not everything that came before it has been applied.

        internal fun unavailable(): List<Unavailable> {
            if (!known || closed) return emptyList()
            val table = compatibility()
            val bridge = table.refusal(ModuleCompatibility.INCOMING_BRIDGE, version)
                ?.let { Unavailable(table?.feature(ModuleCompatibility.INCOMING_BRIDGE)?.nameRu ?: "Функции внешнего модуля", it) }
            // Nobody is asked to update a module that does not name its firmware: it cannot be updated from here.
            val update = table?.feature(ModuleCompatibility.FIRMWARE_UPDATE)?.takeIf { version != null }
                ?.let { row -> table.refusal(row.id, version)?.let { Unavailable(row.nameRu, it) } }
            val reverse = table?.feature(ModuleCompatibility.REVERSE_BRIDGE)?.takeIf { ability() == Dialling.OUTDATED }
                ?.let { row -> table.refusal(row.id, version)?.let { Unavailable(row.nameRu, it) } }
            return listOfNotNull(bridge, update, reverse)
        }

        internal fun ability(): Dialling {
            val table = compatibility()
            return when {
                closed || !known || table?.feature(ModuleCompatibility.REVERSE_BRIDGE) == null -> Dialling.UNKNOWN
                version == null -> if (!extended && legacy == module) Dialling.OUTDATED else Dialling.UNKNOWN
                table.refusal(ModuleCompatibility.REVERSE_BRIDGE, version) == null -> Dialling.READY
                else -> Dialling.OUTDATED
            }
        }

        /** Quiet, and without the offer although nobody knows that the module would refuse it. */
        internal fun unasked() = known && idle && !extended && !closed && !probed

        internal fun closeBy(time: Long) { closeBy = minOf(closeBy, time) }

        /** The channel's own next deadline. */
        internal fun lookAt(): Long? = when {
            closed || closing -> null
            closeBy != Long.MAX_VALUE -> closeBy
            else -> infoBy.takeIf { it != Long.MAX_VALUE && !answered && !nameless }
        }

        internal fun expireInfo(now: Long) {
            if (closeBy == Long.MAX_VALUE && passed(lookAt(), now) && !nameless()) closeBy(now)
        }

        internal fun closeInTime(now: Long) {
            if (closed || closing || now < closeBy) return
            closing = true
            close()
        }

        /** `hfp` and the first `call` have come. */
        fun ready(now: Long) = step {
            known = true
            if (extended) infoBy = now + INFO_MS
            // What an earlier connection has named may have been replaced since.
            if (latest === this) this@FirmwareUpdate.running = if (!extended && legacy == module) RunningFirmware.Unnamed else RunningFirmware.Unknown
        }

        /** Whether an answer that matters may still come, even if it is the last thing that comes. */
        fun listening(): Boolean = step { attempt?.channel === this && needsChannel() || asked && !answered && awaits(module) }

        /**
         * The reader has got a record: the time at which it came. The clock is read under the lock, so against every deadline the
         * record is either late or holds it back until [applied], which has to follow without waiting for anything.
         */
        fun received(clock: () -> Long): Long = step { clock().also { unapplied[this] = it } }

        fun applied() = step {
            unapplied -= this
            endedAt?.let(::end)
        }

        /** Between [received] and [applied]. */
        fun applying(): Boolean = step { this in unapplied }

        fun dialling(): Dialling = step { ability() }

        /** After every `call`. [idle]: neither a call nor SCO. */
        fun called(idle: Boolean) = step {
            this.idle = idle
            if (idle) busy = false else quietSince = null
        }

        /** What to send now, once the writer is free. [calm]: neither the phone, the module nor the link has a call to do with. */
        fun next(now: Long, calm: () -> Boolean): Request? {
            val begins = step {
                if (closed || !extended || !known) return null
                if (!asked) {
                    asked = true
                    return Request(ModuleControlType.FW_QUERY, byteArrayOf())
                }
                attempt?.let { return if (it.channel === this) proceed(it, now) else null }
                mayReserve(now)
            }
            // It asks Android, so not under the lock.
            if (!begins || !calm()) return null
            return step { if (attempt == null && mayReserve(now)) reserve(now) else null }
        }

        private fun mayReserve(now: Long): Boolean {
            val offered = image ?: return false
            val old = running ?: return false
            return old.sha256 != offered.identity.sha256 && !closed && closeBy == Long.MAX_VALUE && !busy && now >= restUntil && bridges.isEmpty() &&
                ringing == null && phone == CallState.IDLE && (failures[module] ?: 0) < MAX_FAILURES && lastId < MAX_ID &&
                compatibility().refusal(ModuleCompatibility.FIRMWARE_UPDATE, old.version) == null
        }

        private fun reserve(now: Long): Request {
            val next = Attempt(++attempts, lastId + 1, this, checkNotNull(running), checkNotNull(image), now)
            attempt = next
            return Request(ModuleControlType.FW_BEGIN, FirmwareWire.begin(next.id, next.image.identity))
        }

        /**
         * The writer's last question before `fw_begin` leaves. After a no nothing has begun, and the line is free.
         * [permitted]: whether the bridge still may begin. It is asked here, so that [transferring] misses no yes that came
         * before the bridge was retired; it must not wait.
         */
        fun mayBegin(calm: Boolean, permitted: () -> Boolean): Boolean = step {
            val reserved = attempt?.takeIf { it.channel === this && it.stage == Stage.RESERVED } ?: return@step false
            (calm && permitted()).also { begins ->
                if (begins) {
                    reserved.stage = Stage.BEGUN
                    lastId = reserved.id
                } else attempt = null
            }
        }

        private fun proceed(current: Attempt, now: Long): Request? {
            if (current.waiting || current.stage != Stage.SENDING) return null
            current.waiting = true
            val size = current.image.identity.size.toInt()
            if (current.sent < size) {
                val offset = current.sent
                val block = current.image.block(offset)
                current.sent += block.size
                current.within(now, REPLY_MS)
                return Request(ModuleControlType.FW_DATA, FirmwareWire.data(current.id, offset.toLong(), block))
            }
            current.stage = Stage.VERIFYING
            current.within(now, END_REPLY_MS)
            current.outcomeBy = now + OUTCOME_MS
            return Request(ModuleControlType.FW_END, FirmwareWire.end(current.id))
        }

        fun info(identity: FirmwareIdentity, at: Long): Boolean = step {
            if (!asked || answered) return@step false
            answered = true
            attempt?.takeIf { it.stage == Stage.VERIFYING && at >= it.outcomeBy }?.let { fail(it, UNCONFIRMED, at) }
            if (at >= infoBy || !identity.possible) return@step nameless()
            unnamed = null
            version = identity.version
            running = identity
            if (latest === this) this@FirmwareUpdate.running = RunningFirmware.Named(identity)
            attempt?.takeIf { it.stage == Stage.VERIFYING && it.channel !== this }?.let { conclude(it, identity, at) }
            true
        }

        /**
         * The module knows the protocol, so this is a fault and not an old firmware. While an outcome is awaited, another
         * channel has to be asked. Otherwise the channel stays for the bridge, just without an update.
         */
        private fun nameless(): Boolean {
            if (awaits(module)) return false
            if (!nameless && unnamed != module) {
                unnamed = module
                record(Entry(null, RunStatus.FAILED, NAMELESS))
            }
            nameless = true
            return true
        }

        private fun conclude(current: Attempt, now: FirmwareIdentity, at: Long) {
            when (now) {
                current.image.identity -> {
                    tell(current, "Прошивка модуля обновлена: ${now.version}.")
                    failures -= module
                }
                current.source -> {
                    val outcome = if (current.switched) "Модуль вернулся к прежней прошивке" else "Обновление не завершилось; работает прежняя прошивка модуля"
                    fail(current, "$outcome: ${now.version}.", at)
                }
                else -> fail(current, "Модуль загрузил другую прошивку; результат обновления не подтверждён.", at)
            }
            attempt = null
        }

        /** [status]: null for a body that the protocol does not know. */
        fun status(status: FirmwareStatus?, at: Long): Boolean = step {
            val current = attempt?.takeIf { it.channel === this && it.stage != Stage.RESERVED && it.stage != Stage.OVER } ?: return@step false
            if (status == null) return@step unclear(current, ORDER, at)
            // The module may stop an attempt at any moment; everything else answers the one question that is open.
            val stopped = status.refusal == FirmwareRefusal.TIMEOUT && !current.switched
            if (status.id != current.id || !current.waiting && !stopped) return@step unclear(current, ORDER, at)
            if (current.waiting && at >= current.replyBy) return@step unclear(current, TIMEOUT, at)
            val size = current.image.identity.size
            when (status.phase) {
                Phase.REFUSED -> refused(current, checkNotNull(status.refusal), at)
                Phase.READY -> current.stage == Stage.BEGUN && accept(current) {
                    current.stage = Stage.SENDING
                    current.within(at, REPLY_MS)
                    current.ready = true
                    ringing?.suppressed = SUPPRESSED
                    tell(current, "Начато обновление прошивки модуля: ${current.source.version} → ${current.image.identity.version}.")
                    undecided.forEach(::missed)
                    undecided.clear()
                }
                Phase.WRITTEN -> current.stage == Stage.SENDING && status.next == current.sent.toLong() && accept(current) {
                    current.within(at, REPLY_MS)
                    val percent = (status.next * 10 / size).toInt() * 10
                    if (percent > current.told) {
                        current.told = percent
                        tell(current, "$SENDING$percent %.")
                    }
                }
                Phase.SWITCHING -> current.stage == Stage.VERIFYING && status.next == size && accept(current) {
                    current.switched = true
                    current.outcomeBy = at + OUTCOME_MS
                    tell(current, SWITCHING)
                }
            } || (status.phase != Phase.REFUSED && unclear(current, ORDER, at))
        }

        private fun accept(current: Attempt, action: () -> Unit): Boolean {
            current.waiting = false
            action()
            return true
        }

        private fun refused(current: Attempt, refusal: FirmwareRefusal, at: Long): Boolean {
            if (refusal == FirmwareRefusal.CALL_BUSY) {
                if (current.stage != Stage.BEGUN) return unclear(current, ORDER, at)
                attempt = null // The bridge may go on with the very call that has won.
                undecided.clear()
                busy = true
                return true
            }
            val reason = when (refusal) {
                FirmwareRefusal.UPDATE_BUSY -> "модуль не готов к обновлению"
                FirmwareRefusal.SIZE -> "размер образа недопустим"
                FirmwareRefusal.IMAGE -> "образ недопустим"
                FirmwareRefusal.WRITE -> "ошибка доступа к флеш-памяти"
                FirmwareRefusal.SHA -> "не совпала контрольная сумма"
                FirmwareRefusal.BOOT_SELECT -> "не выбран новый образ для загрузки"
                FirmwareRefusal.TIMEOUT -> TIMEOUT
                FirmwareRefusal.ORDER, FirmwareRefusal.CALL_BUSY -> ORDER
            }
            val moduleCloses = refusal == FirmwareRefusal.ORDER || refusal == FirmwareRefusal.TIMEOUT
            fail(current, interrupted(reason), at, closeBy = if (moduleCloses) at + MODULE_CLOSES_MS else at)
            return moduleCloses
        }

        /** Whether the channel has to be closed because of something that has not come. */
        fun expired(now: Long): Boolean = step {
            expire(now)
            now >= closeBy
        }

        /** After everything that has been read from the channel. May be said twice, by whoever knows it. */
        fun closed(now: Long) = step { if (this in unapplied) endedAt = endedAt ?: now else end(now) }

        private fun end(now: Long) {
            if (closed) return
            closed = true
            val current = attempt?.takeIf { it.channel === this } ?: return
            when (current.stage) {
                Stage.RESERVED, Stage.OVER -> attempt = null
                Stage.BEGUN, Stage.SENDING -> fail(current, interrupted("связь прервана"), now)
                Stage.VERIFYING -> current.waiting = false
            }
        }
    }

    companion object {
        const val SUPPRESSED = "Входящий звонок не обслужен мостом: обновляется прошивка модуля."
        const val REVERSED = "Входящий GSM-вызов не обслужен: идёт обратный мост."
        const val BROKEN_IMAGE = "Не удалось прочитать образ прошивки модуля из Robby."
        const val RESTARTED = "Обновление прошивки модуля прервано перезапуском Robby"
        private const val NAMELESS = "Модуль не сообщил правильные данные о своей прошивке. На этом подключении она не обновляется."
        private const val STARTED = "Начато обновление прошивки модуля: "
        private const val SENDING = "Передача прошивки модуля: "
        private const val SWITCHING = "Образ прошивки модуля принят. Ожидается перезапуск модуля."
        private const val UNCONFIRMED = "Не удалось подтвердить запуск новой прошивки модуля."
        private const val GAVE_UP = "Не удалось обновить прошивку модуля"
        private const val ORDER = "нарушен порядок передачи"
        private const val TIMEOUT = "истёк срок передачи"

        /** Whether a row with this text tells of an update that is still going on. */
        fun unfinished(text: String?): Boolean =
            text != null && (text.startsWith(STARTED) || text.startsWith(SENDING) || text == SWITCHING)

        private const val INFO_MS = 5_000L
        private const val REPLY_MS = 10_000L
        private const val END_REPLY_MS = 30_000L
        private const val TRANSFER_MS = 900_000L
        private const val OUTCOME_MS = 400_000L
        private const val MODULE_CLOSES_MS = 2_000L
        private const val RELEASE_MS = 5_000L
        private const val REST_MS = 5_000L
        private const val QUIET_MS = 1_000L
        private const val MAX_FAILURES = 3
        private const val MAX_ID = 0xffff_ffffL
    }
}
