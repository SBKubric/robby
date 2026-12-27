package com.sbkubric.robby.applets.sms

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.telephony.SmsManager
import com.sbkubric.robby.appContainer
import com.sbkubric.robby.applets.AppletPermissions
import com.sbkubric.robby.core.applets.SmsApplet
import com.sbkubric.robby.core.applets.SmsFailure
import com.sbkubric.robby.core.applets.SmsSendReport
import com.sbkubric.robby.core.applets.SmsSender
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * `sms.send` on the phone: hands the SMS to `SmsManager`, a long text as several parts, and waits for the sent intent
 * of every part ([SmsSentReceiver]). What their result codes come to is [smsSendReport]; whether to try again is
 * decided in `:core`. Neither the number nor the text is logged.
 */
class AndroidSmsSender(context: Context) : SmsSender {
    private val context = context.applicationContext

    /** The SMS whose answers are awaited, by the id their sent intents carry. */
    private val awaited = ConcurrentHashMap<String, PartResults>()

    override suspend fun send(number: String, text: String): SmsSendReport {
        if (AppletPermissions.missing(context, SmsApplet.SEND).isNotEmpty()) return SmsSendReport.NotSent(SmsFailure.NO_PERMISSION)
        val manager = context.getSystemService(SmsManager::class.java) ?: return SmsSendReport.NotSent(SmsFailure.OTHER)
        val id = UUID.randomUUID().toString()
        return try {
            val parts = manager.divideMessage(text)
            val results = PartResults(parts.size)
            awaited[id] = results
            manager.sendMultipartTextMessage(number, null, parts, ArrayList(parts.indices.map { sentIntent(id, it) }), null)
            withTimeoutOrNull(ANSWER_TIMEOUT_MILLIS) { results.complete.await() }
            smsSendReport(results.codes())
        } catch (e: SecurityException) {
            SmsSendReport.NotSent(SmsFailure.NO_PERMISSION)
        } catch (e: IllegalArgumentException) {
            // SmsManager's own check of the destination, before anything goes to the radio.
            SmsSendReport.NotSent(SmsFailure.BAD_NUMBER)
        } finally {
            awaited.remove(id)
        }
    }

    /** Called by [SmsSentReceiver]; an answer nobody waits for any more (a timeout, a new process) is dropped. */
    fun onSent(id: String, part: Int, resultCode: Int) {
        awaited[id]?.report(part, resultCode)
    }

    private fun sentIntent(id: String, part: Int): PendingIntent = PendingIntent.getBroadcast(
        context,
        0,
        Intent(context, SmsSentReceiver::class.java).setData(SmsSentReceiver.uri(id, part)),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT,
    )

    /** The result code of each part, `null` until its sent intent comes. */
    private class PartResults(parts: Int) {
        private val codes = arrayOfNulls<Int>(parts)
        val complete = CompletableDeferred<Unit>()

        @Synchronized
        fun report(part: Int, resultCode: Int) {
            if (part !in codes.indices) return
            codes[part] = resultCode
            if (codes.none { it == null }) complete.complete(Unit)
        }

        @Synchronized
        fun codes(): List<Int?> = codes.toList()
    }

    private companion object {
        /**
         * How long the result of one SMS is awaited (the radio answers within seconds). It is not a limit of a whole
         * pass of delivery: a pass that sends several SMS waits this long for each of them at worst.
         */
        const val ANSWER_TIMEOUT_MILLIS = 60_000L
    }
}

/**
 * The sent intent of one part of an SMS (an explicit PendingIntent given to `SmsManager`): its result code is
 * the phone's answer, and its data says which SMS and part it is about.
 */
class SmsSentReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val segments = intent.data?.pathSegments.orEmpty()
        val part = segments.getOrNull(1)?.toIntOrNull() ?: return
        context.appContainer.smsSender.onSent(segments[0], part, resultCode)
    }

    companion object {
        /** Unique for each part of each SMS, so that every part gets a PendingIntent of its own. */
        fun uri(id: String, part: Int): Uri =
            Uri.Builder().scheme("robby").authority("sms-sent").appendPath(id).appendPath(part.toString()).build()
    }
}
