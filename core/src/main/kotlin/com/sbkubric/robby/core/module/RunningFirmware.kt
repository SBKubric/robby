package com.sbkubric.robby.core.module

/** What the module itself has said on its current or last connection about the firmware that it runs. */
sealed interface RunningFirmware {
    /** It has not been connected, has not answered yet, or its answer makes no sense. */
    data object Unknown : RunningFirmware

    /** Its firmware does not know the question. */
    data object Unnamed : RunningFirmware
    data class Named(val identity: FirmwareIdentity) : RunningFirmware
}

/** For the owner. The instruction for flashing by wire compares this very line. */
fun RunningFirmware.line(): String = "Прошивка модуля: " + when (this) {
    RunningFirmware.Unknown -> "нет данных"
    RunningFirmware.Unnamed -> "не сообщает версию"
    is RunningFirmware.Named -> "${identity.version} · ${identity.sha256.take(8).lowercase()}"
}
