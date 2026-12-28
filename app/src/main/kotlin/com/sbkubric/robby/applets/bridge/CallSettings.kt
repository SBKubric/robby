package com.sbkubric.robby.applets.bridge

import com.sbkubric.robby.applets.module.ModuleClosure
import com.sbkubric.robby.core.bridge.DialRules
import com.sbkubric.robby.core.bridge.SipAccount
import com.sbkubric.robby.core.bridge.SipDirectory
import com.sbkubric.robby.core.log.Run
import com.sbkubric.robby.core.log.RunStatus
import com.sbkubric.robby.core.module.update.FirmwareUpdate
import java.time.Instant

/**
 * Device-local settings; never put this object into logs, backups or a saved UI state.
 *
 * One object is one revision: the bridge that was opened with it works for as long as it is the very object in force.
 * [accounts] are the SIP directory, with who may call through the server phone's SIM ([SipAccount.canCallViaSim]);
 * [dialRules] say which numbers such a call may dial. Neither is exported with the scenarios.
 */
data class CallSettings(
    val enabled: Boolean = false,
    val address: String = "",
    val sipPassword: String = "",
    val accounts: List<SipAccount> = emptyList(),
    val timeoutSeconds: Int = DEFAULT_TIMEOUT_SECONDS,
    val dialRules: DialRules = DialRules(),
) {
    override fun toString(): String = "CallSettings(redacted)"

    internal fun validationError(): Issue? = when {
        timeoutSeconds !in TIMEOUT_RANGE -> Issue.TIMEOUT
        (enabled || address.isNotEmpty()) && !ADDRESS.matches(address) -> Issue.ADDRESS
        (enabled && sipPassword.isBlank()) || !sipPassword.fitsUtf8(1024) -> Issue.SIP_PASSWORD
        (enabled && accounts.isEmpty()) || accounts.size > MAX_ACCOUNTS || accounts.any {
            SipDirectory.isReserved(it.login) || !it.name.fitsUtf8(128)
        } || accounts.map { it.login }.toSet().size != accounts.size -> Issue.ACCOUNTS
        else -> null
    }

    internal enum class Issue { TIMEOUT, ADDRESS, SIP_PASSWORD, ACCOUNTS }

    private fun String.fitsUtf8(max: Int): Boolean = length <= max && '\u0000' !in this &&
        Charsets.UTF_8.newEncoder().canEncode(this) && encodeToByteArray().size <= max

    companion object {
        const val SIP_IDENTITY = "robby@sip.sbkubric.com"
        const val DEFAULT_TIMEOUT_SECONDS = 25
        internal const val MAX_ACCOUNTS = 128
        private val ADDRESS = Regex("(?:[0-9A-F]{2}:){5}[0-9A-F]{2}")
        val TIMEOUT_RANGE = 1..Int.MAX_VALUE
    }
}

/**
 * What the owner is shown for a number typed in the settings or in a scenario: what would be dialled, and whether
 * the rules allow it. The number is for the screen only: it is not printed.
 */
internal sealed interface DialPreview {
    data object Empty : DialPreview
    data object NotANumber : DialPreview
    data class Allowed(val number: String) : DialPreview {
        override fun toString(): String = "Allowed(redacted)"
    }
    data class Denied(val number: String) : DialPreview {
        override fun toString(): String = "Denied(redacted)"
    }
}

internal fun DialRules.preview(input: String): DialPreview {
    if (input.isBlank()) return DialPreview.Empty
    val number = normalize(input) ?: return DialPreview.NotANumber
    return if (allows(number)) DialPreview.Allowed(number) else DialPreview.Denied(number)
}

/**
 * The rules with the number that [input] stands for listed among the allowed or the denied ones, and not among
 * the others. `null` if it is not a number that can be listed, is listed there already, or the lists are full.
 */
internal fun DialRules.listing(input: String, allow: Boolean): DialRules? {
    val number = normalize(input)?.takeIf { DialRules.isDialable(it) } ?: return null
    if (number in if (allow) allowExact else denyExact) return null
    val allowed = if (allow) allowExact + number else allowExact - number
    val denied = if (allow) denyExact - number else denyExact + number
    if (allowed.size + denied.size > DialRules.MAX_EXACT) return null
    return DialRules(domesticDefault, allowed, denied)
}

/** The rules without the exact number [canonical] in either list. */
internal fun DialRules.unlisting(canonical: String): DialRules =
    DialRules(domesticDefault, allowExact - canonical, denyExact - canonical)

data class CallStatus(
    val sipReady: Boolean = false,
    val moduleReady: Boolean = false,
    val problem: String? = null,
    val moduleProblem: ModuleClosure? = null,
    /** Android may put the app to sleep in the middle of a call. */
    val batteryRestricted: Boolean = false,
    /** For the owner: what has taken the module away from the bridge for a while. */
    val paused: String? = null,
    /** The module is getting other firmware, its restart included; calls are not bridged meanwhile. */
    val updating: Boolean = false,
    /** What the connected module's firmware is too old for. */
    val unavailable: List<FirmwareUpdate.Unavailable> = emptyList(),
)

/** The entry of the activity log for a bridge that has started although Android may put it to sleep. */
internal fun batteryWarning(time: Instant) = Run(
    scenarioId = "bridge", scenarioName = "Мост внешнего модуля", time = time, status = RunStatus.DONE,
    message = "Мост запущен, но Android может усыпить Robby во время звонка. Разрешите работу без ограничений батареи.",
)

/** The entry of the activity log for a bridge that cannot get its channel back from Android. */
internal fun stuckWarning(time: Instant) = Run(
    scenarioId = "bridge", scenarioName = "Мост внешнего модуля", time = time, status = RunStatus.FAILED,
    message = "Мост не работает: ${ModuleClosure.NOT_RELEASED.text}.",
)

/** The entry of the activity log for a module that cannot agree on the window: see audio-over-rfcomm.md, 3.12. */
internal fun windowWarning(time: Instant) = Run(
    scenarioId = "bridge", scenarioName = "Мост внешнего модуля", time = time, status = RunStatus.DONE,
    message = "Модуль не поддерживает настройку окна; обновите прошивку модуля.",
)

/** Scenario values contain only the explicit selection, never the SIP directory or credentials. */
internal class BridgeRecipients(accounts: List<SipAccount>) {
    val choices = accounts.filter { !SipDirectory.isReserved(it.login) }.sortedBy { it.login }
    private val directory = SipDirectory(choices)

    fun resolve(value: String): Set<String> = directory.recipients(value)

    fun only(logins: Set<String>): String = ONLY + logins.sorted().joinToString(",")

    companion object {
        const val ALL = "all"
        const val ONLY = "only:"
    }
}
