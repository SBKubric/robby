import com.sbkubric.robby.applets.module.ModuleCalls
import com.sbkubric.robby.core.bridge.CallBridge.Effect
import com.sbkubric.robby.core.bridge.CallBridge.Event as BridgeEvent
import com.sbkubric.robby.core.bridge.CallBridge.SipDialog
import com.sbkubric.robby.core.module.DialEnd
import com.sbkubric.robby.core.module.DialRefusal
import com.sbkubric.robby.core.module.DialState
import com.sbkubric.robby.core.module.DialState.Phase
import com.sbkubric.robby.core.module.DialWire
import com.sbkubric.robby.core.module.FirmwareRefusal
import com.sbkubric.robby.core.module.FirmwareStatus
import com.sbkubric.robby.core.module.FirmwareWire
import com.sbkubric.robby.core.module.ModuleControlFrame
import com.sbkubric.robby.core.module.ModuleControlType as Type
import com.sbkubric.robby.core.module.update.FirmwareUpdate.Dialling
import java.io.IOException
import kotlin.random.Random

/**
 * Calls that the module dials, between the app's link (or its codec and ModuleCalls alone) and the firmware's own
 * reverse_call.c and radio.c (reverse_loopback_client.c). Only the phone behind the headset link is made up here.
 */
private const val NUMBER = "+7300" + "0000000" // Nobody's.

// What the phone does by itself, and what it does when it is told to: see reverse_loopback_client.c.
private const val CLCC = 1
private const val ATD = 2
private const val CHUP = 4
private const val NO_CHUP = 8
private const val OVER = 0
private const val TALKS = 1
private const val DIALS = 2
private const val RINGS = 3
private const val SCO = 4
private const val NO_SCO = 5
private const val ONLY_A_ROW = 6

private fun end(end: DialEnd) = "END/${end.name}"
private fun DialState.text() = end?.let(::end) ?: refusal?.let { "REFUSED/${it.name}" } ?: phase.name

/** One call of a channel, as the bridge deals with it. */
private class Dialled(val app: AppSide, val channel: AppSide.Channel) {
    val sid = checkNotNull(channel.link.bindOutgoing()) { "The link has no line" }
    private val states get() = channel.events.filterIsInstance<BridgeEvent.DialProgress>().filter { it.callId == sid }.map { it.state }
    val token get() = states.last().token

    init {
        check(channel.link.dispatch(Effect.Dial(sid, NUMBER, app.now + 1_000))) { "The link takes no number" }
        AppSide.await("the number to leave") { channel.events.any { it is BridgeEvent.Dialled && it.callId == sid } }
    }

    /** All that the module has said of it. */
    fun expect(vararg expected: String) {
        // The module believes in the end of an unanswered call after 150 ms.
        if (expected.last().startsWith("END")) repeat(8) { if (states.size < expected.size) app.pass(50) }
        AppSide.await("${expected.last()}; so far ${states.map { it.text() }}, closure ${channel.link.closure}") { states.size >= expected.size }
        same("The states", expected.toList(), states.map { it.text() })
        same("The channel", null, channel.link.closure)
    }

    fun end() = check(channel.link.dispatch(Effect.HangUpGsm(sid))) { "The link takes no end" }

    /** The line is free again, and quiet for as long as the module wants. */
    fun over() {
        channel.link.release(sid)
        AppSide.await("a quiet line") { channel.link.quiet() }
        app.pass(1_500)
        same("The module is busy", 0, app.phone("busy"))
    }
}

private fun AppSide.phone(name: String) = report(name, 'Q')
private fun AppSide.habits(habits: Int) = tell('q', habits)
private fun AppSide.does(what: Int) = tell('p', what)

private fun AppSide.ready(): AppSide.Channel {
    val channel = open()
    AppSide.await("fw_info") { updates.dialling() == Dialling.READY && channel.link.quiet() }
    return channel
}

private fun linked(name: String, what: String, run: (AppSide) -> String) = Case(name, what) { module ->
    val app = AppSide(module, null)
    try {
        app.headset()
        run(app)
    } finally {
        runCatching(app::stop)
    }
}

/** The codec and ModuleCalls without the link, in lockstep with the module. */
private class Bare(private val module: Module) {
    val phone = UpdatedPhone(module, null)
    var calls = ModuleCalls({ phone.isOpen }, { phone.now }, 1)
        private set
    var sid = 0L
        private set
    var asked = false
        private set
    val heard = mutableListOf<DialState>()
    val statuses = mutableListOf<FirmwareStatus>()
    /** What the app would have closed the channel for. */
    var refused: String? = null
        private set
    /** The report that has made the app believe in a second GSM call. */
    var second: String? = null
        private set
    val script = mutableListOf<String>()

    init { phone.raw = ::receive }

    private fun receive(frame: ModuleControlFrame) {
        if (frame.type == Type.FW_STATUS) statuses += FirmwareWire.status(frame.payload)
        val state = if (frame.type == Type.DIAL_STATE) DialWire.state(frame.payload) else null
        try {
            when (frame.type) {
                Type.CALL -> if (calls.state(frame, phone.now) is BridgeEvent.CallWaiting && second == null) second = frame.payload.toHexString()
                Type.ACK, Type.ERROR -> calls.reply(frame, phone.now)
                Type.DIAL_STATE -> calls.dialState(frame, phone.now)
                else -> Unit
            }
        } catch (_: IOException) {
            val what = if (state == null) "${frame.type} ${frame.payload.toHexString()}" else
                "${state.text()} (${frame.payload.toHexString()}) after ${heard.lastOrNull()?.text() ?: "nothing"}, ${if (asked) "stopped by the app" else "the app has not asked for the end"}"
            if (refused == null) refused = what
        }
        state?.let(heard::add)
    }

    fun open() {
        phone.cut()
        module.ask('P')
        calls = ModuleCalls({ phone.isOpen }, { phone.now }, 1)
        sid = 0
        asked = false
        refused = null
        second = null
        heard.clear()
        statuses.clear()
        script.clear()
        phone.headset()
        phone.openRaw()
        phone.send(Type.FW_QUERY)
    }

    fun dial() {
        sid = checkNotNull(calls.bindOutgoing())
        val command = checkNotNull(perform(Effect.Dial(sid, NUMBER, phone.now + 1_000)))
        check(calls.dialLeaves(command, allowed = true))
        phone.send(command.type, command.sid, command.body)
    }

    fun end() {
        asked = true
        perform(Effect.HangUpGsm(sid)) ?: return
        calls.endLeaves(sid)?.let { phone.send(it.type, it.sid, it.body) }
    }

    private fun perform(effect: Effect): ModuleCalls.Command? {
        var pending: ModuleCalls.Pending? = null
        if (!calls.enqueue(effect) { pending = it; true }) return null
        return calls.prepare(checkNotNull(pending), answerAllowed = false).command
    }

    fun tell(command: Char, argument: Int = 0) = phone.receive(module.ask(command, argument))
    fun state(name: String) = checkNotNull(module.report('Q')[name])

    fun pass(millis: Int) {
        var left = millis
        while (left > 0 && phone.isOpen) {
            val step = minOf(left, 4_000)
            phone.tick(step.toLong())
            if (phone.isOpen) phone.send(Type.PING)
            left -= step
        }
    }

    val over get() = heard.lastOrNull()?.phase.let { it == Phase.END || it == Phase.REFUSED }
}

private fun bare(name: String, what: String, run: (Bare) -> String) = Case(name, what) { module ->
    val bare = Bare(module)
    module.story = { bare.script + bare.phone.tape }
    run(bare)
}

/** Whatever a phone may do, in any order and at any time around the borders of the table. */
private fun Bare.wander(random: Random) {
    fun step(what: String, act: () -> Unit) {
        script += what
        act()
    }
    tell('q', CLCC or if (random.nextInt(8) == 0) NO_CHUP else CHUP)
    if (random.nextInt(12) == 0) tell('n', random.nextInt(1, 5).also { script += "rows $it" })
    step("dial", ::dial)
    var stage = 0 // How far the call has got.
    for (turn in 1..40) {
        if (over || !phone.isOpen || refused != null) return
        val dialling = state("at") == 2 // REV_AT_DIAL
        when (random.nextInt(20)) {
            in 0..5 -> if (dialling) {
                val code = if (random.nextInt(3) > 0) 0 else random.nextInt(1, 5)
                step("ATD: $code") { tell('a', code) }
            } else if (random.nextInt(4) == 0) random.nextInt(2, 5).let { step("unasked: $it") { tell('a', it) } }
            in 6..10 -> if (stage < 3) {
                stage = if (stage == 0) DIALS - 1 else stage + 1
                step("phone: ${listOf("", "dials", "rings", "talks")[stage]}") { tell('p', if (stage == 3) TALKS else stage + 1) }
            }
            11 -> if (stage > 0) step("phone: over") { tell('p', OVER) }
            12 -> step("SCO") { tell('p', SCO) }
            13 -> step("no SCO") { tell('p', NO_SCO) }
            14 -> if (random.nextInt(6) == 0) step("RING") { tell('I') }
            15 -> if (!asked && random.nextInt(3) == 0) step("the app ends it", ::end)
            else -> listOf(10, 149, 150, 500, 999, 1_000, 1_800, 4_000, 9_000, 11_000, 13_000, 60_000)[random.nextInt(12)].let {
                step("$it ms") { pass(it) }
            }
        }
    }
    pass(80_000)
}

private val cases = listOf(
    linked("dial-call", "dial, STARTED, OWNED, ANSWERED, sound, hangup, END; then the far side ends one") { app ->
        val channel = app.ready()
        val first = Dialled(app, channel)
        same("The first sid", DialWire.sid(1), first.sid)
        first.expect("STARTED", "OWNED")
        val token = first.token
        app.does(RINGS)
        app.does(SCO)
        app.does(TALKS)
        first.expect("STARTED", "OWNED", "ANSWERED")
        check(channel.link.dispatch(Effect.StartAudio(first.sid, SipDialog("office", "rx:1"))))
        AppSide.await("the sound") { channel.sound }
        same("The sound at the module", 1, app.phone("media"))
        check(channel.link.dispatch(Effect.StopAudio(first.sid)))
        first.end()
        first.expect("STARTED", "OWNED", "ANSWERED", end(DialEnd.CANCELLED))
        same("Token of the END", token, first.token)
        same("ATD, CHUP, sound", listOf(1, 1, 0), listOf("dials", "chups", "media").map(app::phone))
        app.does(NO_SCO)
        first.over()

        val second = Dialled(app, channel)
        same("The second sid", DialWire.sid(2), second.sid)
        app.does(SCO)
        app.does(TALKS)
        second.expect("STARTED", "OWNED", "ANSWERED")
        check(second.token > token) { "An old token" }
        app.does(OVER)
        second.expect("STARTED", "OWNED", "ANSWERED", end(DialEnd.ENDED))
        same("CHUP", 1, app.phone("chups"))
        "END/01 after our hangup, END/00 after the far side's; one ATD each, one CHUP in all"
    },
    linked("dial-cancel", "the end before ATD, before the proof, of an own call, and of one that is never proved") { app ->
        val channel = app.ready()
        app.habits(ATD or CHUP)
        val early = Dialled(app, channel)
        early.end()
        early.expect(end(DialEnd.CANCELLED))
        app.tell('c')
        same("ATD, CHUP", listOf(0, 0), listOf("dials", "chups").map(app::phone))
        early.over()

        app.habits(CLCC or CHUP)
        val unproved = Dialled(app, channel)
        unproved.expect("STARTED")
        unproved.end()
        AppSide.await("the stop at the module") { app.report("lease") == 0 && channel.link.closure == null && app.phone("dials") == 1 }
        app.pass(100)
        app.tell('a', 0)
        app.does(DIALS)
        unproved.expect("STARTED", end(DialEnd.CANCELLED))
        same("CHUP before anything is told to be ours", 1, app.phone("chups"))
        unproved.over()

        app.habits(CLCC or ATD or CHUP)
        val own = Dialled(app, channel)
        own.expect("STARTED", "OWNED")
        own.end()
        own.expect("STARTED", "OWNED", end(DialEnd.CANCELLED))
        same("CHUP", 2, app.phone("chups"))
        own.over()

        app.habits(CLCC or CHUP)
        val silent = Dialled(app, channel)
        silent.expect("STARTED")
        silent.end()
        app.pass(100)
        app.tell('a', 0)
        app.pass(13_800)
        silent.expect("STARTED")
        app.pass(200)
        silent.expect("STARTED", end(DialEnd.UNCONFIRMED))
        same("CHUP", 2, app.phone("chups"))
        "END/01 without ATD; END/01 with a CHUP of a call proved after the stop; END/01 of an own one; END/08 at 14 s without a CHUP"
    },
    linked("dial-refused", "REFUSED 01, 03, 04, 05") { app ->
        val channel = app.ready()
        fun refused(reason: DialRefusal, before: () -> Unit, after: () -> Unit) {
            before()
            val call = Dialled(app, channel)
            call.expect("REFUSED/${reason.name}")
            after()
            call.over()
        }
        refused(DialRefusal.NOT_IDLE, { app.does(ONLY_A_ROW) }, { app.does(OVER) })
        same("ATD", 0, app.phone("dials"))
        refused(DialRefusal.NOT_ACCEPTED, { app.tell('d', 1) }, { app.tell('d', 0) })
        refused(DialRefusal.BUSY, {
            app.ring()
            AppSide.await("the ring") { !channel.link.quiet() }
            app.callEnds()
            AppSide.await("the idle line") { channel.link.quiet() }
        }, {})
        check(runCatching { DialWire.number("+0" + NUMBER.drop(2)) }.isFailure) { "The app's codec sends any number" }
        refused(DialRefusal.NUMBER, { channel.instead = { app.module.ask('u') } }, {})
        same("CHUP", 0, app.phone("chups"))
        "each without ATD and CHUP, the channel stays; 03 only behind the app's codec, which sends no such number"
    },
    linked("dial-unproved", "the phone lists another number: END 06") { app ->
        val channel = app.ready()
        app.tell('n', 1)
        val call = Dialled(app, channel)
        call.expect("STARTED", end(DialEnd.UNPROVED))
        same("CHUP", 0, app.phone("chups"))
        app.tell('n', 0)
        app.does(OVER)
        call.over()
        Dialled(app, channel).expect("STARTED", "OWNED")
        "no CHUP; the next call on the channel is proved"
    },
    linked("dial-timeout", "60 s without an answer: END 05") { app ->
        val channel = app.ready()
        val call = Dialled(app, channel)
        call.expect("STARTED", "OWNED")
        app.pass(59_900)
        call.expect("STARTED", "OWNED")
        app.pass(200)
        call.expect("STARTED", "OWNED", end(DialEnd.EXPIRED))
        same("CHUP", 1, app.phone("chups"))
        "the module itself, at 60 s, with one CHUP"
    },
    linked("dial-lost", "the channel breaks during an own call") { app ->
        val first = app.ready()
        val call = Dialled(app, first)
        app.does(SCO)
        app.does(TALKS)
        call.expect("STARTED", "OWNED", "ANSWERED")
        app.habits(ATD or CHUP)
        first.cut()
        first.awaitEnd()
        AppSide.await("the loss") { first.events.lastOrNull() == BridgeEvent.ModuleLost(call.sid) }
        same("CHUP before the fresh CLCC", 0, app.phone("chups"))
        val early = app.open()
        early.awaitEnd()
        check(!early.link.isReady) { "A channel during the cleanup" }
        app.tell('c')
        same("CHUP, busy, HFP disconnects", listOf(1, 0, 0), listOf("chups", "busy", "hfp").map(app::phone))
        app.does(NO_SCO)
        app.habits(CLCC or ATD or CHUP)
        app.pass(1_500)
        val second = app.ready()
        app.pass(1_000)
        same("News of the old call", emptyList<BridgeEvent>(), second.events.toList())
        val next = Dialled(app, second)
        same("The numbers begin anew", call.sid, next.sid)
        next.expect("STARTED", "OWNED")
        next.end()
        next.expect("STARTED", "OWNED", end(DialEnd.CANCELLED))
        "one CHUP by the module itself, no channel until then; the new one hears nothing of the old call and begins with sid 1"
    },
    bare("dial-replay", "a sid that is not the next one closes the channel") { bare ->
        val number = DialWire.number(NUMBER)
        bare.open()
        bare.dial()
        bare.phone.send(Type.DIAL, bare.sid, number)
        check(!bare.phone.isOpen && bare.phone.moduleClosed) { "The same sid twice" }
        same("ATD", 1, bare.state("dials"))
        bare.open()
        bare.phone.send(Type.DIAL, DialWire.sid(2), number)
        check(!bare.phone.isOpen && bare.phone.moduleClosed) { "The second sid first" }
        bare.open()
        bare.phone.send(Type.DIAL_CANCEL, DialWire.sid(1))
        check(!bare.phone.isOpen && bare.phone.moduleClosed) { "The end of a sid that has not been" }
        same("ATD", 0, bare.state("dials"))
        "closed by the module; no second ATD"
    },
    Case("dial-update", "`dial` during an update and fw_begin during a call") { module ->
        val app = AppSide(module, image)
        try {
            app.headset()
            var sent = 0
            val first = app.open { onBlock = { sent = it; if (it > 20) Thread.sleep(5) } }
            AppSide.await("the transfer") { sent > 20 }
            val refused = Dialled(app, first)
            refused.expect("REFUSED/${DialRefusal.UPDATING.name}")
            same("ATD", 0, app.phone("dials"))
            first.awaitEnd()
            same("Image selected, restarts", listOf(1, 1), listOf("selects", "restarts").map { app.report(it) })
            // The app's own link holds the next update back for as long as there is a call.
            app.headset()
            val second = app.ready()
            app.pass(1_500)
            val call = Dialled(app, second)
            call.expect("STARTED", "OWNED")
            app.updates.offer(bundled(imageFile("0.3.0", segment = 1_000, seed = 3)))
            app.pass(6_000)
            same("Begun", 1, app.report("begins"))
            call.end()
            call.expect("STARTED", "OWNED", end(DialEnd.CANCELLED))
            call.over()
            AppSide.await("the update after the call") { app.report("begins") == 2 }
        } finally {
            runCatching(app::stop)
        }
        // And the module refuses it from an app that does not.
        val bare = Bare(module)
        bare.open()
        bare.tell('q', CLCC or ATD or CHUP)
        bare.dial()
        same("Before fw_begin", listOf("STARTED", "OWNED"), bare.heard.map { it.text() })
        bare.phone.send(Type.FW_BEGIN, body = FirmwareWire.begin(1, bundled(imageFile("0.4.0", segment = 1_000, seed = 4)).identity))
        same("fw_begin", listOf(FirmwareStatus(1, FirmwareStatus.Phase.REFUSED, FirmwareRefusal.CALL_BUSY, 0)), bare.statuses)
        bare.tell('p', TALKS)
        same("The call goes on", "ANSWERED", bare.heard.last().text())
        "REFUSED/02 without ATD, and the update succeeds; fw_begin waits for the end of the call; the module answers 7f/01 to it"
    },
    bare("dial-answer", "the answer as Android tells of it: `call=1`, then `callsetup=0`") { bare ->
        for (gap in listOf(0, 10, 140)) {
            bare.open()
            bare.tell('q', CLCC or ATD or CHUP)
            bare.dial()
            bare.tell('p', RINGS)
            bare.tell('p', SCO)
            bare.tell('1')
            bare.pass(gap)
            bare.tell('0')
            same("The module", listOf("STARTED", "OWNED", "ANSWERED"), bare.heard.map { it.text() })
            check(bare.second == null) { "The app takes `call` ${bare.second} for a second GSM call and stops its own, $gap ms before ANSWERED" }
        }
        "no word of a second call"
    },
    bare("dial-late", "ATD's OK comes at 11.5 s, the call is answered without SCO: END 09 without our stop") { bare ->
        bare.open()
        bare.tell('q', CLCC or CHUP)
        bare.dial()
        bare.tell('p', DIALS)
        bare.pass(11_500)
        bare.tell('p', TALKS)
        bare.tell('a', 0)
        bare.pass(4_100)
        same("The module", listOf("STARTED", end(DialEnd.NO_SOUND)), bare.heard.map { it.text() })
        same("CHUP", 1, bare.state("chups"))
        check(bare.refused == null) { "The app closes the channel because of ${bare.refused}" }
        "accepted"
    },
    bare("dial-pairs", "every END that the firmware sends against what ModuleCalls accepts") { bare ->
        val seen = sortedMapOf<String, Int>()
        val refused = sortedMapOf<String, Pair<Int, List<String>>>()
        val closed = sortedMapOf<String, Pair<Int, List<String>>>()
        val episodes = System.getenv("ROBBY_DIAL_EPISODES")?.toInt() ?: 4_000
        val seed = System.getenv("ROBBY_DIAL_SEED")?.toInt() ?: 1
        repeat(episodes) {
            bare.open()
            bare.wander(Random(seed * 1_000_003 + it))
            val states = bare.heard.map { state -> state.text() }
            if (bare.over) seen.merge("${states.dropLast(1).lastOrNull() ?: "nothing"} → ${states.last()}${if (bare.asked) ", asked" else ""}", 1, Int::plus)
            bare.refused?.let { what ->
                val key = what.replace(Regex("\\([0-9a-f]+\\) "), "")
                refused[key] = refused[key]?.let { (n, script) -> n + 1 to listOf(script, bare.script.toList()).minBy { it.size } } ?: (1 to bare.script.toList())
            }
            if (bare.phone.moduleClosed) {
                val key = "after ${states.lastOrNull() ?: "nothing"}"
                closed[key] = closed[key]?.let { (n, script) -> n + 1 to listOf(script, bare.script.toList()).minBy { it.size } } ?: (1 to bare.script.toList())
            }
        }
        bare.script.clear()
        bare.phone.tape.clear()
        val table = seen.entries.joinToString("\n           ") { (pair, n) -> "$n × $pair" }
        check(refused.isEmpty() && closed.isEmpty()) {
            (refused.map { (what, found) -> "The app closes the channel because of $what: ${found.first} of $episodes, e.g. ${found.second}" } +
                closed.map { (what, found) -> "The module closes the channel $what: ${found.first} of $episodes, e.g. ${found.second}" })
                .joinToString("\n         ") + "\n           $table"
        }
        "$episodes calls, ${seen.size} pairs, all accepted:\n           $table"
    },
)

fun main(args: Array<String>) = runCases("calls from the phone", cases, args)
