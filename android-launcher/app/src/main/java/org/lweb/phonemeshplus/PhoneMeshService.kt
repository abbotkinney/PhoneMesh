package org.lweb.phonemeshplus

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder

/** Foreground owner for Nearby/Wi-Fi Aware transports and the durable packet queue. */
class PhoneMeshService : Service() {
    private lateinit var runtime: PhoneMeshRuntime
    private val listener: (PhoneMeshEvent) -> Unit = { event ->
        if (event is PhoneMeshEvent.SosReceived) postSosNotification(event)
        if (event is PhoneMeshEvent.VoiceReceived) postVoicemailNotification()
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannels()
        startForeground(FOREGROUND_ID, serviceNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        runtime = PhoneMeshRuntime.get(this)
        runtime.addListener(listener)
        runtime.startTransports()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        runtime.startTransports()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        if (::runtime.isInitialized) {
            runtime.removeListener(listener)
            runtime.stop()
        }
        super.onDestroy()
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= 26) {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel(SERVICE_CHANNEL, "PhoneMesh mesh", NotificationManager.IMPORTANCE_LOW))
            manager.createNotificationChannel(NotificationChannel(ALERT_CHANNEL, "PhoneMesh alerts", NotificationManager.IMPORTANCE_HIGH))
        }
    }

    private fun serviceNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, LauncherActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, SERVICE_CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("PhoneMesh is active")
            .setContentText("Background mesh relay and encrypted voicemail service is running")
            .setContentIntent(open)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun postSosNotification(event: PhoneMeshEvent.SosReceived) {
        val notification = Notification.Builder(this, ALERT_CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle("Private SOS from ${event.senderAlias}")
            .setContentText(event.message)
            .setStyle(Notification.BigTextStyle().bigText(event.message))
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setAutoCancel(true)
            .build()
        getSystemService(NotificationManager::class.java).notify(SOS_NOTIFICATION_ID, notification)
    }

    private fun postVoicemailNotification() {
        val notification = Notification.Builder(this, ALERT_CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle("New PhoneMesh voicemail")
            .setContentText("A new encrypted voice note arrived.")
            .setAutoCancel(true)
            .build()
        getSystemService(NotificationManager::class.java).notify(VOICEMAIL_NOTIFICATION_ID, notification)
    }

    companion object {
        private const val SERVICE_CHANNEL = "phonemesh_service"
        private const val ALERT_CHANNEL = "phonemesh_alerts"
        private const val FOREGROUND_ID = 7101
        private const val SOS_NOTIFICATION_ID = 7102
        private const val VOICEMAIL_NOTIFICATION_ID = 7103
    }
}
