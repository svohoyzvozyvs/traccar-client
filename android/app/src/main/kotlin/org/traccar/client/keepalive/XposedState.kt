package org.traccar.client.keepalive

import android.os.Build
import android.util.Log
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import java.util.concurrent.atomic.AtomicBoolean
import org.traccar.client.xposed.TraccarXposedEntry

/**
 * 现代 LibXposed API 102 服务桥接与状态持有单例（参考 xinyi-relay XposedServiceBridge）。
 *
 * 通过 io.github.libxposed.service.XposedServiceHelper 接收框架推送的 XposedService Binder：
 * - 精准检测模块激活状态、框架版本及已授权作用域（无需再 Hook 本应用自身进程）
 * - 通过 XposedService.getRemotePreferences 将保活钩子开关实时同步给 system_server
 */
object XposedState {

    private const val TAG = "TraccarXposedState"
    private val registered = AtomicBoolean(false)

    @Volatile
    private var service: XposedService? = null

    @Volatile
    private var onBindSync: ((XposedService) -> Unit)? = null

    @Volatile
    var frameworkName: String? = null
        private set

    @Volatile
    var frameworkVersion: String? = null
        private set

    @Volatile
    var apiVersion: Int = -1
        private set

    fun register(onBound: ((XposedService) -> Unit)? = null) {
        if (onBound != null) {
            onBindSync = onBound
            service?.let { bound ->
                runCatching { onBound(bound) }
            }
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (!registered.compareAndSet(false, true)) return
        runCatching {
            XposedServiceHelper.registerListener(object : XposedServiceHelper.OnServiceListener {
                override fun onServiceBind(boundService: XposedService) {
                    service = boundService
                    runCatching {
                        frameworkName = boundService.frameworkName
                        frameworkVersion = boundService.frameworkVersion
                        apiVersion = boundService.apiVersion
                        Log.i(
                            TAG,
                            "LibXposed service bound: $frameworkName $frameworkVersion (API $apiVersion), scope=${boundService.scope}",
                        )
                    }
                    onBindSync?.let { callback ->
                        runCatching { callback(boundService) }
                    }
                }

                override fun onServiceDied(deadService: XposedService) {
                    if (service === deadService) {
                        service = null
                        Log.w(TAG, "LibXposed service died")
                    }
                }
            })
        }.onFailure { error ->
            registered.set(false)
            Log.d(TAG, "XposedServiceHelper.registerListener unavailable: ${error.message}")
        }
    }

    @JvmStatic
    fun checkActive(): Boolean {
        return service != null
    }

    fun syncRemotePrefs(
        oomAdj: Boolean,
        antiKill: Boolean,
        standbyBypass: Boolean,
        antiFreeze: Boolean = true,
        targetService: XposedService? = service,
    ): Boolean {
        val active = targetService ?: return false
        return runCatching {
            val remotePrefs = active.getRemotePreferences(TraccarXposedEntry.REMOTE_PREFS_GROUP)
            remotePrefs.edit()
                .putBoolean(TraccarXposedEntry.KEY_XPOSED_OOM_ADJ, oomAdj)
                .putBoolean(TraccarXposedEntry.KEY_XPOSED_ANTI_KILL, antiKill)
                .putBoolean(TraccarXposedEntry.KEY_XPOSED_STANDBY_BYPASS, standbyBypass)
                .putBoolean(TraccarXposedEntry.KEY_XPOSED_ANTI_FREEZE, antiFreeze)
                .apply()
            true
        }.onFailure { error ->
            Log.w(TAG, "syncRemotePrefs failed: ${error.message}")
        }.getOrDefault(false)
    }
}
