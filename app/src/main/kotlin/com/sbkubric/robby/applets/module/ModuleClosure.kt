package com.sbkubric.robby.applets.module

import com.sbkubric.robby.core.module.ModuleChannel
import com.sbkubric.robby.core.module.ModuleWireException.Reason

/** Why there is no channel to the module. The [text] is shown and logged as is: never add addresses, keys or content. */
enum class ModuleClosure(val text: String) {
    OUTDATED("обновите прошивку модуля"),
    NOT_RELEASED("прежний канал к модулю не закрылся, нужен перезапуск приложения: остановите Robby в настройках Android и откройте снова"),
    NOT_OPENED("канал Bluetooth не открылся"),
    HEADSET_LOST("модуль не подключён как гарнитура"),
    CLOSED("модуль закрыл канал"),
    NO_ANSWER("модуль не ответил при подключении"),
    NO_CALL_STATE("модуль не сообщил состояние вызова"),
    SILENT("15 секунд не было данных от модуля"),
    SILENT_IN_CALL("3 секунды не было данных от модуля во время разговора"),
    UNCONFIRMED("модуль 2 секунды не подтверждал звук"),
    WRITE_STALLED("отправка модулю остановилась на 2 секунды"),
    WRITE_FAILED("ошибка отправки модулю"),
    BAD_DATA("модуль прислал неизвестные данные"),
    BAD_ORDER("нарушен порядок данных модуля"),
    BAD_TAG("данные модуля не прошли проверку подлинности"),
    QUEUE_FULL("очередь обмена с модулем переполнена"),
    REVOKED("команда модулю отменена перед отправкой"),
    UPDATE("обмен прошивкой с модулем прерван"),
    FAULT("внутренняя ошибка моста");

    /** For a line of its own. */
    val sentence: String get() = text.replaceFirstChar(Char::uppercase) + "."

    internal companion object {
        fun of(reason: Reason): ModuleClosure = when (reason) {
            Reason.FORMAT, Reason.VERSION -> BAD_DATA
            Reason.SEQUENCE, Reason.EXHAUSTED -> BAD_ORDER
            Reason.AUTHENTICATION -> BAD_TAG
            Reason.CLOSED -> CLOSED
        }
    }
}

/** What the attempts to reach the module add up to, and when the next one may begin. */
internal class ModuleHealth {
    /** Null while there is nothing to explain. */
    @Volatile var problem: ModuleClosure? = null
        private set
    private var refusals = 0
    private var openAfter = Long.MIN_VALUE
    private var windowRefused = false
    private var refusalTold = false

    /** True once: the module works with the first window after it has closed the channel over another one. */
    @Synchronized
    fun ready(): Boolean {
        refusals = 0
        problem = null
        return (windowRefused && !refusalTold).also { if (it) refusalTold = true }
    }

    /** For the next channel. One refusal is enough: the old firmware refuses every time. */
    @Synchronized
    fun window(wanted: Int): Int = if (windowRefused) ModuleChannel.FIRST_WINDOW else wanted

    /** The transport of the last channel does not close, so there cannot be another one. */
    fun stuck() { problem = ModuleClosure.NOT_RELEASED }

    /**
     * [greeted]: the module has said a valid `hello` in this channel, so it knows the protocol. [phoneIdle]: there was no
     * call on the phone. During a call of its own a module of any version may turn the channel away. [window]: of this
     * channel; the firmware that knows only the first one closes the channel as soon as it reads another in SETUP.
     *
     * [extended]: SETUP has offered firmware updates. True: the module, still connected as a headset, does not know the
     * offer. That is expected of the old firmware, so it is no problem, counts for nothing and says nothing about the window.
     */
    @Synchronized
    fun closed(
        reason: ModuleClosure, greeted: Boolean, now: Long, phoneIdle: Boolean = true, window: Int = ModuleChannel.FIRST_WINDOW,
        extended: Boolean = false, headsetKept: Boolean = true,
    ): Boolean {
        openAfter = now + RETRY_AFTER_MS
        if (extended && headsetKept && !greeted && reason == ModuleClosure.CLOSED) return true
        if (reason == ModuleClosure.CLOSED && !greeted && phoneIdle && !extended && window != ModuleChannel.FIRST_WINDOW) windowRefused = true
        when {
            greeted -> refusals = 0
            // Otherwise there was no channel, or the phone gave it up for a reason of its own.
            phoneIdle && reason != ModuleClosure.NOT_OPENED && reason != ModuleClosure.HEADSET_LOST -> refusals++
        }
        problem = if (refusals >= REFUSALS_OF_OLD_FIRMWARE) ModuleClosure.OUTDATED else reason
        return false
    }

    @Synchronized
    fun mayOpen(now: Long): Boolean = now >= openAfter

    private companion object {
        const val RETRY_AFTER_MS = 1_000
        const val REFUSALS_OF_OLD_FIRMWARE = 3
    }
}
