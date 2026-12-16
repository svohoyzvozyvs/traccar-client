package org.traccar.client.keepalive

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.traccar.client.xposed.TraccarXposedEntry

/**
 * 保活中枢管理器，统一协调 Root 模式、LibXposed 系统级钩子、无障碍模式与应用层策略。
 */
object KeepAliveManager {

    private const val TAG = "TraccarKeepAlive"
    private const val PREFS_NAME = "traccar_keepalive_prefs"

    const val KEY_ROOT_OOM_LOCK = "keepalive_root_oom_lock"
    const val KEY_ROOT_WHITELIST = "keepalive_root_whitelist"
    const val KEY_ROOT_WATCHDOG = "keepalive_root_watchdog"
    const val KEY_ACCESSIBILITY = "keepalive_accessibility"
    const val KEY_XPOSED_OOM_ADJ = TraccarXposedEntry.KEY_XPOSED_OOM_ADJ
    const val KEY_XPOSED_ANTI_KILL = TraccarXposedEntry.KEY_XPOSED_ANTI_KILL
    const val KEY_XPOSED_STANDBY_BYPASS = TraccarXposedEntry.KEY_XPOSED_STANDBY_BYPASS
    const val KEY_XPOSED_ANTI_FREEZE = TraccarXposedEntry.KEY_XPOSED_ANTI_FREEZE

    private val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var accessibilityGuardJob: Job? = null

    private fun getPrefs(context: Context): SharedPreferences {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    private fun ensureXposedServiceRegistered(context: Context) {
        val appContext = context.applicationContext
        XposedState.register { boundService ->
            val prefs = getPrefs(appContext)
            XposedState.syncRemotePrefs(
                oomAdj = prefs.getBoolean(KEY_XPOSED_OOM_ADJ, true),
                antiKill = prefs.getBoolean(KEY_XPOSED_ANTI_KILL, true),
                standbyBypass = prefs.getBoolean(KEY_XPOSED_STANDBY_BYPASS, true),
                antiFreeze = prefs.getBoolean(KEY_XPOSED_ANTI_FREEZE, true),
                targetService = boundService,
            )
        }
    }

    private fun syncXposedPrefs(
        context: Context,
        oomAdj: Boolean,
        antiKill: Boolean,
        standbyBypass: Boolean,
        antiFreeze: Boolean,
    ) {
        ensureXposedServiceRegistered(context)
        XposedState.syncRemotePrefs(oomAdj, antiKill, standbyBypass, antiFreeze)
    }

    fun isRootOomLockEnabled(context: Context): Boolean {
        return getPrefs(context).getBoolean(KEY_ROOT_OOM_LOCK, false)
    }

    /**
     * 应用启动或系统开机时初始化保活策略（如果有配置则自动生效并恢复）
     */
    suspend fun onAppStart(context: Context) = withContext(Dispatchers.IO) {
        ensureXposedServiceRegistered(context)

        val prefs = getPrefs(context)
        val oomLock = prefs.getBoolean(KEY_ROOT_OOM_LOCK, false)
        val watchdog = prefs.getBoolean(KEY_ROOT_WATCHDOG, false)
        val accessibility = prefs.getBoolean(KEY_ACCESSIBILITY, false)

        syncXposedPrefs(
            context = context,
            oomAdj = prefs.getBoolean(KEY_XPOSED_OOM_ADJ, true),
            antiKill = prefs.getBoolean(KEY_XPOSED_ANTI_KILL, true),
            standbyBypass = prefs.getBoolean(KEY_XPOSED_STANDBY_BYPASS, true),
            antiFreeze = prefs.getBoolean(KEY_XPOSED_ANTI_FREEZE, true),
        )

        val hasRoot = if (oomLock || watchdog || accessibility) RootShellExecutor.canUseRoot() else false

        if (oomLock && hasRoot) {
            RootShellExecutor.lockOomScoreAdj()
        }

        if (watchdog && hasRoot) {
            val running = RootShellExecutor.isWatchdogRunning(context.packageName)
            val upToDate = RootShellExecutor.isWatchdogScriptUpToDate(
                context = context,
                packageName = context.packageName,
                guardAccessibility = accessibility,
                lockOom = oomLock,
            )
            if (!running || !upToDate) {
                RootShellExecutor.startWatchdog(
                    context = context,
                    packageName = context.packageName,
                    guardAccessibility = accessibility,
                    lockOom = oomLock,
                )
            }
        }

        if (accessibility) {
            if (!TraccarAccessibilityService.isAccessibilityEnabled(context) && hasRoot) {
                Log.i(TAG, "onAppStart: accessibility was disconnected, restoring via Root...")
                RootShellExecutor.enableAccessibilityServiceViaRoot(
                    context = context,
                    packageName = context.packageName,
                    serviceClass = TraccarAccessibilityService::class.java.canonicalName
                        ?: "${context.packageName}.keepalive.TraccarAccessibilityService",
                )
            }
            startPeriodicAccessibilityGuard(context)
        }
    }

    /**
     * 启动应用内的定时无障碍服务巡检（每 30 秒检测一次，掉线自动静默重连）
     */
    fun startPeriodicAccessibilityGuard(context: Context) {
        if (accessibilityGuardJob?.isActive == true) return
        val appContext = context.applicationContext
        accessibilityGuardJob = managerScope.launch {
            Log.i(TAG, "Periodic accessibility guard started.")
            while (isActive) {
                delay(30_000L)
                val prefs = getPrefs(appContext)
                val configured = prefs.getBoolean(KEY_ACCESSIBILITY, false)
                if (!configured) break
                val isAlive = TraccarAccessibilityService.isAccessibilityEnabled(appContext)
                if (!isAlive && RootShellExecutor.canUseRoot()) {
                    Log.w(TAG, "Periodic guard detected accessibility service was dropped, auto restoring via Root...")
                    RootShellExecutor.enableAccessibilityServiceViaRoot(
                        context = appContext,
                        packageName = appContext.packageName,
                        serviceClass = TraccarAccessibilityService::class.java.canonicalName
                            ?: "${appContext.packageName}.keepalive.TraccarAccessibilityService",
                    )
                }
            }
        }
    }

    fun stopPeriodicAccessibilityGuard() {
        accessibilityGuardJob?.cancel()
        accessibilityGuardJob = null
    }

    /**
     * 采集当前系统的保活全量状态数据返回给 Flutter 端
     */
    suspend fun getStatus(context: Context): Map<String, Any?> = withContext(Dispatchers.IO) {
        ensureXposedServiceRegistered(context)

        val prefs = getPrefs(context)
        val hasRoot = RootShellExecutor.canUseRoot()
        val oomAdj = RootShellExecutor.getOomScoreAdj()
        val watchdogRunning = if (hasRoot) RootShellExecutor.isWatchdogRunning(context.packageName) else false
        val accessibilityActive = TraccarAccessibilityService.isAccessibilityEnabled(context)
        val xposedActive = XposedState.checkActive() ||
            (hasRoot && RootShellExecutor.isLSPosedModuleEnabledInSystem(context.packageName))
        val batteryIgnored = isIgnoringBatteryOptimizations(context)

        Log.i(
            TAG,
            "KeepAlive getStatus: isXposedActive=$xposedActive (serviceBound=${XposedState.checkActive()}), " +
                "oomScoreAdj=$oomAdj, watchdog=$watchdogRunning, accessibility=$accessibilityActive, hasRoot=$hasRoot",
        )

        mapOf(
            "hasRoot" to hasRoot,
            "oomScoreAdj" to oomAdj,
            "isWatchdogRunning" to watchdogRunning,
            "isAccessibilityActive" to accessibilityActive,
            "isXposedActive" to xposedActive,
            "isIgnoringBatteryOptimizations" to batteryIgnored,
            "rootOomLockConfigured" to prefs.getBoolean(KEY_ROOT_OOM_LOCK, false),
            "rootWhitelistConfigured" to prefs.getBoolean(KEY_ROOT_WHITELIST, false),
            "rootWatchdogConfigured" to prefs.getBoolean(KEY_ROOT_WATCHDOG, false),
            "accessibilityConfigured" to prefs.getBoolean(KEY_ACCESSIBILITY, false),
            "xposedOomAdjConfigured" to prefs.getBoolean(KEY_XPOSED_OOM_ADJ, true),
            "xposedAntiKillConfigured" to prefs.getBoolean(KEY_XPOSED_ANTI_KILL, true),
            "xposedStandbyBypassConfigured" to prefs.getBoolean(KEY_XPOSED_STANDBY_BYPASS, true),
            "xposedAntiFreezeConfigured" to prefs.getBoolean(KEY_XPOSED_ANTI_FREEZE, true),
        )
    }

    /**
     * 更新并立即应用保活配置项
     */
    suspend fun applySettings(context: Context, settings: Map<String, Any>): Map<String, Any?> = withContext(Dispatchers.IO) {
        val prefs = getPrefs(context)
        val editor = prefs.edit()

        var oomLock = prefs.getBoolean(KEY_ROOT_OOM_LOCK, false)
        var watchdog = prefs.getBoolean(KEY_ROOT_WATCHDOG, false)
        var accessibility = prefs.getBoolean(KEY_ACCESSIBILITY, false)
        var xposedOomAdj = prefs.getBoolean(KEY_XPOSED_OOM_ADJ, true)
        var xposedAntiKill = prefs.getBoolean(KEY_XPOSED_ANTI_KILL, true)
        var xposedStandbyBypass = prefs.getBoolean(KEY_XPOSED_STANDBY_BYPASS, true)
        var xposedAntiFreeze = prefs.getBoolean(KEY_XPOSED_ANTI_FREEZE, true)
        var watchdogConfigChanged = false
        var xposedConfigChanged = false

        if (settings.containsKey("rootOomLock")) {
            oomLock = settings["rootOomLock"] as? Boolean ?: false
            editor.putBoolean(KEY_ROOT_OOM_LOCK, oomLock)
            watchdogConfigChanged = true
            if (oomLock && RootShellExecutor.canUseRoot()) {
                RootShellExecutor.lockOomScoreAdj()
            }
        }

        if (settings.containsKey("rootWhitelist")) {
            val enabled = settings["rootWhitelist"] as? Boolean ?: false
            editor.putBoolean(KEY_ROOT_WHITELIST, enabled)
            if (enabled && RootShellExecutor.canUseRoot()) {
                RootShellExecutor.injectWhitelists(context.packageName)
            }
        }

        if (settings.containsKey("accessibility")) {
            accessibility = settings["accessibility"] as? Boolean ?: false
            editor.putBoolean(KEY_ACCESSIBILITY, accessibility)
            watchdogConfigChanged = true
            if (accessibility) {
                startPeriodicAccessibilityGuard(context)
            } else {
                stopPeriodicAccessibilityGuard()
            }
        }

        if (settings.containsKey("rootWatchdog")) {
            watchdog = settings["rootWatchdog"] as? Boolean ?: false
            editor.putBoolean(KEY_ROOT_WATCHDOG, watchdog)
            watchdogConfigChanged = true
        }

        if (settings.containsKey("xposedOomAdj")) {
            xposedOomAdj = settings["xposedOomAdj"] as? Boolean ?: true
            editor.putBoolean(KEY_XPOSED_OOM_ADJ, xposedOomAdj)
            xposedConfigChanged = true
        }

        if (settings.containsKey("xposedAntiKill")) {
            xposedAntiKill = settings["xposedAntiKill"] as? Boolean ?: true
            editor.putBoolean(KEY_XPOSED_ANTI_KILL, xposedAntiKill)
            xposedConfigChanged = true
        }

        if (settings.containsKey("xposedStandbyBypass")) {
            xposedStandbyBypass = settings["xposedStandbyBypass"] as? Boolean ?: true
            editor.putBoolean(KEY_XPOSED_STANDBY_BYPASS, xposedStandbyBypass)
            xposedConfigChanged = true
        }

        if (settings.containsKey("xposedAntiFreeze")) {
            xposedAntiFreeze = settings["xposedAntiFreeze"] as? Boolean ?: true
            editor.putBoolean(KEY_XPOSED_ANTI_FREEZE, xposedAntiFreeze)
            xposedConfigChanged = true
        }

        editor.apply()

        if (xposedConfigChanged) {
            syncXposedPrefs(context, xposedOomAdj, xposedAntiKill, xposedStandbyBypass, xposedAntiFreeze)
        }

        if (watchdogConfigChanged) {
            if (watchdog && RootShellExecutor.canUseRoot()) {
                RootShellExecutor.startWatchdog(
                    context = context,
                    packageName = context.packageName,
                    guardAccessibility = accessibility,
                    lockOom = oomLock,
                )
            } else if (!watchdog) {
                RootShellExecutor.stopWatchdog(context.packageName)
            }
        }

        getStatus(context)
    }

    /**
     * 检查是否已忽略电池优化
     */
    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            return pm?.isIgnoringBatteryOptimizations(context.packageName) ?: false
        }
        return true
    }

    /**
     * 请求忽略电池优化弹窗
     */
    fun requestIgnoreBatteryOptimizations(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:${context.packageName}")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
            } catch (e: Exception) {
                Log.w(TAG, "Request ignore battery optimizations failed: ${e.message}")
            }
        }
    }

    /**
     * 跳转至系统无障碍设置页面
     */
    fun openAccessibilitySettings(context: Context) {
        try {
            val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        } catch (e: Exception) {
            Log.w(TAG, "Open accessibility settings failed: ${e.message}")
        }
    }

    /**
     * 通过 Root 权限免手动一键激活无障碍服务
     */
    suspend fun enableAccessibilityViaRoot(context: Context): Boolean = withContext(Dispatchers.IO) {
        if (!RootShellExecutor.canUseRoot()) return@withContext false
        val serviceClass = TraccarAccessibilityService::class.java.canonicalName ?: return@withContext false
        val ok = RootShellExecutor.enableAccessibilityServiceViaRoot(context, context.packageName, serviceClass)
        if (ok) {
            val prefs = getPrefs(context)
            prefs.edit().putBoolean(KEY_ACCESSIBILITY, true).apply()
            startPeriodicAccessibilityGuard(context)
            if (prefs.getBoolean(KEY_ROOT_WATCHDOG, false)) {
                RootShellExecutor.startWatchdog(
                    context = context,
                    packageName = context.packageName,
                    guardAccessibility = true,
                    lockOom = prefs.getBoolean(KEY_ROOT_OOM_LOCK, false),
                )
            }
        }
        ok
    }
}
