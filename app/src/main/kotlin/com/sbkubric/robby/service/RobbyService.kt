package com.sbkubric.robby.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import com.sbkubric.robby.MainActivity
import com.sbkubric.robby.R
import com.sbkubric.robby.appContainer
import com.sbkubric.robby.applets.battery.BatteryReceiver
import com.sbkubric.robby.core.applets.TelegramApplet
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * The always-on foreground service that keeps Robby alive on the server phone.
 * Event sources that the system delivers only to a running process are registered while it runs (the battery);
 * it runs the delivery of recorded runs ([DeliveryLoop]) and shows «Telegram сломан» while the connector is broken.
 */
class RobbyService : Service() {

    private var battery: BatteryReceiver? = null
    private var brokenAlert: Job? = null

    override fun onCreate() {
        super.onCreate()
        val container = appContainer
        battery = BatteryReceiver(container).also { it.register(this) }
        container.delivery.start(container.appScope)
        val alert = BrokenConnectorAlert(this)
        val telegram = container.catalog.applets.first { it.id == TelegramApplet.ID }.name
        brokenAlert = container.appScope.launch { container.telegram.brokenReason.collect { alert.update(telegram, it) } }
    }

    override fun onDestroy() {
        appContainer.calls.stop()
        battery?.unregister(this)
        battery = null
        appContainer.delivery.stop()
        brokenAlert?.cancel()
        brokenAlert = null
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        appContainer.calls.start()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun buildNotification(): Notification {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.service_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply { description = getString(R.string.service_channel_description) }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)

        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.service_notification_title))
            .setContentText(getString(R.string.service_notification_text))
            .setContentIntent(openApp)
            .setOngoing(true)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private companion object {
        const val CHANNEL_ID = "service"
        const val NOTIFICATION_ID = 1
    }
}
