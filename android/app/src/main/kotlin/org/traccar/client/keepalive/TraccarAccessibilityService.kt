package org.traccar.client.keepalive

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Traccar Client 专用无障碍保活锚定服务（参考 xinyi-relay 无障碍服务生命周期管理）。
 * 系统对启用的无障碍服务具备系统级重启保证（一旦因异常或极端内存被杀，系统会自动复活）。
 * 所有周期性 Root OOM 补锁均在后台 IO 协程执行，避免在主线程调用 su 导致卡顿或 ANR。
 */
class TraccarAccessibilityService : AccessibilityService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var heartbeatJob: Job? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        isRunning = true
        Log.i(TAG, "TraccarAccessibilityService connected.")
        startHeartbeatLoop()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // 无障碍保活锚定服务，不监听或收集任何界面事件，保护用户隐私
    }

    override fun onInterrupt() {
        Log.w(TAG, "TraccarAccessibilityService interrupted.")
    }

    override fun onDestroy() {
        isRunning = false
        heartbeatJob?.cancel()
        heartbeatJob = null
        serviceScope.cancel()
        Log.i(TAG, "TraccarAccessibilityService destroyed.")
        super.onDestroy()
    }

    private fun startHeartbeatLoop() {
        if (heartbeatJob?.isActive == true) return
        heartbeatJob = serviceScope.launch {
            while (isActive) {
                checkAndWakeup()
                delay(HEARTBEAT_INTERVAL_MS)
            }
        }
    }

    private fun checkAndWakeup() {
        try {
            // 无障碍服务本身驻留在主进程，享有系统级自动重启保障；
            // 此处在 IO 线程周期性确保 Root OOM Score 保持 -1000 锁定，避免主线程阻塞
            if (KeepAliveManager.isRootOomLockEnabled(applicationContext)) {
                val currentAdj = RootShellExecutor.getOomScoreAdj()
                if (currentAdj != -1000) {
                    RootShellExecutor.lockOomScoreAdj()
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "checkAndWakeup error: ${e.message}")
        }
    }

    companion object {
        private const val TAG = "TraccarAccessibility"
        private const val HEARTBEAT_INTERVAL_MS = 60_000L

        @Volatile
        var isRunning: Boolean = false
            private set

        fun isAccessibilityEnabled(context: Context): Boolean {
            return isRunning || isAccessibilitySettingsEnabled(context)
        }

        private fun isAccessibilitySettingsEnabled(context: Context): Boolean {
            val fullClass = TraccarAccessibilityService::class.java.canonicalName
                ?: "${context.packageName}.keepalive.TraccarAccessibilityService"
            val expectedFull = "${context.packageName}/$fullClass"
            val expectedShort = "${context.packageName}/${fullClass.removePrefix(context.packageName)}"
            val enabledServices = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            ) ?: return false

            return enabledServices
                .split(":")
                .asSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .any { service ->
                    service.equals(expectedFull, ignoreCase = true) ||
                        service.equals(expectedShort, ignoreCase = true)
                }
        }
    }
}
