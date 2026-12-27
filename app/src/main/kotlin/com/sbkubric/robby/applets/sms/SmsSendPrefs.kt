package com.sbkubric.robby.applets.sms

import android.content.Context
import com.sbkubric.robby.core.applets.SmsSendMemory
import com.sbkubric.robby.core.applets.SmsSendStore
import kotlinx.serialization.json.Json

/**
 * Keeps what `sms.send` has to remember across a restart in app-private preferences: action keys and times only,
 * neither numbers nor texts. Written at once, before the SMS is handed to the phone: the process may die any moment.
 */
class SmsSendPrefs(context: Context) : SmsSendStore {

    private val prefs = context.getSharedPreferences("sms_send", Context.MODE_PRIVATE)

    override fun load(): SmsSendMemory =
        prefs.getString(MEMORY, null)?.let { runCatching { Json.decodeFromString(SmsSendMemory.serializer(), it) }.getOrNull() }
            ?: SmsSendMemory()

    /** @throws IllegalStateException if the phone could not write it: the SMS must not be sent then. */
    override fun save(memory: SmsSendMemory) {
        val written = prefs.edit().putString(MEMORY, Json.encodeToString(SmsSendMemory.serializer(), memory)).commit()
        check(written) { "Не удалось сохранить отметку отправки SMS" }
    }

    private companion object {
        const val MEMORY = "memory"
    }
}
