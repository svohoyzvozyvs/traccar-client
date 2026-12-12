package org.traccar.client.keepalive

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * 静默唤醒服务，负责在被看门狗唤醒时提供前台承接并复活主链路。
 */
class KeepAliveWakeupService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channelId = "traccar_keepalive_channel"
            val channel = NotificationChannel(
                channelId,
                "Traccar KeepAlive Wakeup",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Internal channel used for silent keep-alive wakeups"
                setShowBadge(false)
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(channel)

            val notification = Notification.Builder(this, channelId)
                .setContentTitle("Traccar Client")
                .setContentText("Keep-alive service active")
                .setSmallIcon(android.R.drawable.ic_menu_mylocation)
                .build()

            // Android 14+ (targetSdk >= 34) 必须显式传入 foregroundServiceType
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    WAKEUP_NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION,
                )
            } else {
                startForeground(WAKEUP_NOTIFICATION_ID, notification)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val source = intent?.getStringExtra("source") ?: "unknown"
        Log.d(TAG, "KeepAliveWakeupService triggered by: $source")

        val appContext = applicationContext
        serviceScope.launch {
            try {
                KeepAliveManager.onAppStart(appContext)
            } catch (t: Throwable) {
                Log.w(TAG, "KeepAliveWakeupService onAppStart error: ${t.message}")
            } finally {
                stopSelfResult(startId)
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "TraccarWakeup"
        private const val WAKEUP_NOTIFICATION_ID = 9527
    }
}
