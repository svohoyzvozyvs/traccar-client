package org.traccar.client.xposed

import android.content.SharedPreferences
import android.util.Log
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Traccar Client LSPosed / Xposed 系统级保活核心入口。
 *
 * 架构与规则同步自 xinyi-relay / magisk-xposed-kit 的保活钩子设计：
 * 1. 目标包自身 (org.traccar.client)：打桩标记激活状态，供 Flutter UI 和保活中枢展示。
 * 2. 系统服务进程 (android / system / system_server)：
 *    - OOM_APPLY: 兼容 Android 17 (psc.OomAdjuster) 与传统 OomAdjuster.applyOomAdjLSP
 *    - KILL_GUARD: ProcessRecord.killLocked 活体映射校验 + 仅拦截自动杀进程 (reason=13)
 *    - PACKAGE_KILL_GUARD: ProcessList.killPackageProcessesLSP 拦截 MIUI/HyperOS 后台清理
 *    - STANDBY_BUCKET / STANDBY_IDLE / STANDBY_FORCE_IDLE: AppStandbyController 多重载精确匹配
 *    - 兼容兜底: ActivityManagerService.killBackgroundProcesses
 *
 * Doze 豁免不在此处 Hook（避免破坏系统全局 DeviceIdle 状态机），而是通过系统真实白名单注入。
 */
class TraccarXposedEntry : IXposedHookLoadPackage {

    private val platform = KeepAlivePlatformAdapter(TARGET_PACKAGE)
    private val lastLogAt = ConcurrentHashMap<String, Long>()
    private val systemHooksInstalled = AtomicBoolean(false)

    @Volatile
    private var cachedXPrefs: SharedPreferences? = null

    @Volatile
    private var xPrefsInitAttempted: Boolean = false

    @Volatile
    private var lastFlagsReloadAt: Long = 0L

    @Volatile
    private var cachedFlags: KeepAliveFlags = KeepAliveFlags(
        ready = true,
        oomAdj = true,
        antiKill = true,
        standbyBypass = true,
    )

    companion object {
        private const val TAG = "TraccarXposed"
        const val TARGET_PACKAGE = "org.traccar.client"
        const val XPOSED_PREFS_NAME = "traccar_xposed_keepalive_prefs"
        const val KEY_XPOSED_OOM_ADJ = "xposed_oom_adj"
        const val KEY_XPOSED_ANTI_KILL = "xposed_anti_kill"
        const val KEY_XPOSED_STANDBY_BYPASS = "xposed_standby_bypass"

        private const val LOG_INTERVAL_MS = 60_000L
        private const val FLAGS_RELOAD_INTERVAL_MS = 2_000L

        // MIUI/HyperOS may surface system_server under multiple package/process names.
        private val SYSTEM_PACKAGES = setOf("android", "system")
        private val SYSTEM_PROCESSES = setOf("system", "android", "system_server")

        @JvmStatic
        @Volatile
        var isModuleActive: Boolean = false

        @JvmStatic
        fun checkActive(): Boolean {
            return isModuleActive
        }
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        val packageName = lpparam.packageName ?: return

        if (packageName == TARGET_PACKAGE) {
            isModuleActive = true
            try {
                XposedHelpers.findAndHookMethod(
                    "org.traccar.client.keepalive.XposedState",
                    lpparam.classLoader,
                    "checkActive",
                    object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            param.result = true
                        }
                    },
                )
                Log.i(TAG, "LSPosed active hook applied to XposedState in $TARGET_PACKAGE.")
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to hook checkActive in self process: ${t.message}")
            }
            return
        }

        val processName = lpparam.processName
        val isSystemServer = packageName in SYSTEM_PACKAGES &&
            (processName.isNullOrBlank() || processName in SYSTEM_PROCESSES)
        if (isSystemServer && systemHooksInstalled.compareAndSet(false, true)) {
            installSystemServerHooks(lpparam.classLoader)
        }
    }

    private fun currentFlags(): KeepAliveFlags {
        val now = System.currentTimeMillis()
        if (now - lastFlagsReloadAt < FLAGS_RELOAD_INTERVAL_MS) {
            return cachedFlags
        }
        lastFlagsReloadAt = now

        val prefs = getOrCreateXSharedPreferences()
        if (prefs != null) {
            runCatching {
                val hasChangedMethod = prefs.javaClass.methods.firstOrNull {
                    it.name == "hasFileChanged" && it.parameterTypes.isEmpty()
                }
                val reloadMethod = prefs.javaClass.methods.firstOrNull {
                    it.name == "reload" && it.parameterTypes.isEmpty()
                }
                val changed = (hasChangedMethod?.invoke(prefs) as? Boolean) ?: true
                if (changed) {
                    reloadMethod?.invoke(prefs)
                }
                cachedFlags = KeepAliveFlags(
                    ready = true,
                    oomAdj = prefs.getBoolean(KEY_XPOSED_OOM_ADJ, true),
                    antiKill = prefs.getBoolean(KEY_XPOSED_ANTI_KILL, true),
                    standbyBypass = prefs.getBoolean(KEY_XPOSED_STANDBY_BYPASS, true),
                )
            }.onFailure { error ->
                logRateLimited("prefs_read_err", "KeepAliveHook pref read fallback: ${error.message}")
            }
        }
        return cachedFlags
    }

    private fun getOrCreateXSharedPreferences(): SharedPreferences? {
        if (xPrefsInitAttempted) return cachedXPrefs
        xPrefsInitAttempted = true
        cachedXPrefs = runCatching {
            val clazz = Class.forName("de.robv.android.xposed.XSharedPreferences")
            val ctor = clazz.getConstructor(String::class.java, String::class.java)
            ctor.newInstance(TARGET_PACKAGE, XPOSED_PREFS_NAME) as? SharedPreferences
        }.getOrNull()
        return cachedXPrefs
    }

    private fun installSystemServerHooks(classLoader: ClassLoader) {
        XposedBridge.log("$TAG: loading in system_server; target=$TARGET_PACKAGE")
        hookOomAdjuster(classLoader)
        hookKillProcess(classLoader)
        hookPackageKill(classLoader)
        hookKillBackgroundProcessesFallback(classLoader)
        hookAppStandbyController(classLoader)
    }

    // ── OomAdjuster ──────────────────────────────────────────────────────────

    private fun hookOomAdjuster(classLoader: ClassLoader) {
        val owner = resolveOomOwner(classLoader) ?: run {
            Log.d(TAG, "skip OOM_APPLY: no supported OomAdjuster target")
            return
        }
        val targets = KeepAliveHookTargets.oomApply.filter { it.shape.owner == owner.name }
        val resolved = resolveTarget(KeepAliveCapability.OOM_APPLY, owner, targets) ?: return
        hookResolvedMethod(
            owner = owner,
            method = resolved.method,
            hook = object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val record = param.args.getOrNull(0) ?: return
                    if (platform.adjustOomAdj(record, currentFlags())) {
                        logRateLimited("oom_adjust", "updated OomAdjuster process state for $TARGET_PACKAGE")
                    }
                }
            },
        )
    }

    private fun resolveOomOwner(classLoader: ClassLoader): Class<*>? {
        return KeepAliveHookTargets.oomApplyOwners.firstNotNullOfOrNull { className ->
            runCatching { Class.forName(className, false, classLoader) }
                .onFailure { Log.d(TAG, "skip oom target $className: ${it.message}") }
                .getOrNull()
        }
    }

    // ── ProcessRecord.killLocked ─────────────────────────────────────────────

    private fun hookKillProcess(classLoader: ClassLoader) {
        runCatching {
            val owner = Class.forName("com.android.server.am.ProcessRecord", false, classLoader)
            val resolved = resolveTarget(KeepAliveCapability.KILL_GUARD, owner, KeepAliveHookTargets.killLocked)
                ?: return
            val reasonIndex = requireNotNull(resolved.target.valueIndex)
            val subReasonIndex = requireNotNull(resolved.target.secondaryValueIndex)
            hookResolvedMethod(
                owner = owner,
                method = resolved.method,
                hook = object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val record = param.thisObject ?: return
                        val flags = currentFlags()
                        if (!flags.ready || !flags.antiKill) return
                        val mappings = platform.activeRecordMappings(record)
                        val reason = param.args.getOrNull(reasonIndex) as? Int
                        val subReason = param.args.getOrNull(subReasonIndex) as? Int
                        if (
                            KeepAlivePolicy.shouldSuppressKill(
                                enabled = flags.ready,
                                target = flags.antiKill,
                                targetProcess = TARGET_PACKAGE,
                                processName = mappings.processName,
                                reason = reason,
                                subReason = subReason,
                                nameMapping = mappings.nameCurrent,
                                pidMapping = mappings.pidCurrent,
                            )
                        ) {
                            param.result = null
                            logRateLimited(
                                "kill_guard",
                                "suppressed automatic kill for $TARGET_PACKAGE reason=$reason subReason=$subReason",
                            )
                        }
                    }
                },
            )
        }.onFailure {
            Log.w(TAG, "failed to hook ProcessRecord.killLocked: ${it.message}")
        }
    }

    // ── ProcessList.killPackageProcessesLSP ──────────────────────────────────

    private fun hookPackageKill(classLoader: ClassLoader) {
        runCatching {
            val owner = Class.forName("com.android.server.am.ProcessList", false, classLoader)
            val resolved = resolveTarget(
                KeepAliveCapability.PACKAGE_KILL_GUARD,
                owner,
                KeepAliveHookTargets.packageKill,
            ) ?: return
            val packageIndex = requireNotNull(resolved.target.packageIndex)
            val reasonIndex = requireNotNull(resolved.target.valueIndex)
            val subReasonIndex = requireNotNull(resolved.target.secondaryValueIndex)
            hookResolvedMethod(
                owner = owner,
                method = resolved.method,
                hook = object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val flags = currentFlags()
                        if (!flags.ready || !flags.antiKill) return
                        val packageName = param.args.getOrNull(packageIndex) as? String
                        val reason = param.args.getOrNull(reasonIndex) as? Int
                        val subReason = param.args.getOrNull(subReasonIndex) as? Int
                        if (
                            KeepAlivePolicy.shouldSuppressPackageKill(
                                enabled = flags.ready,
                                target = flags.antiKill,
                                targetPackage = TARGET_PACKAGE,
                                packageName = packageName,
                                reason = reason,
                                subReason = subReason,
                                callerWillRestart = param.args.getOrNull(4) as? Boolean,
                                doit = param.args.getOrNull(6) as? Boolean,
                                evenPersistent = param.args.getOrNull(7) as? Boolean,
                                setRemoved = param.args.getOrNull(8) as? Boolean,
                                uninstalling = param.args.getOrNull(9) as? Boolean,
                            )
                        ) {
                            param.result = false
                            logRateLimited(
                                "package_kill_guard",
                                "suppressed automatic package kill for $TARGET_PACKAGE reason=$reason subReason=$subReason",
                            )
                        }
                    }
                },
            )
        }.onFailure {
            Log.w(TAG, "failed to hook ProcessList.killPackageProcessesLSP: ${it.message}")
        }
    }

    // ── AMS.killBackgroundProcesses fallback ─────────────────────────────────

    private fun hookKillBackgroundProcessesFallback(classLoader: ClassLoader) {
        runCatching {
            XposedHelpers.findAndHookMethod(
                "com.android.server.am.ActivityManagerService",
                classLoader,
                "killBackgroundProcesses",
                String::class.java,
                Int::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val flags = currentFlags()
                        if (!flags.ready || !flags.antiKill) return
                        val pkg = param.args.getOrNull(0) as? String
                        if (pkg == TARGET_PACKAGE) {
                            param.result = null
                            logRateLimited(
                                "kill_bg_fallback",
                                "intercepted AMS.killBackgroundProcesses for $TARGET_PACKAGE",
                            )
                        }
                    }
                },
            )
        }.onFailure {
            Log.d(TAG, "killBackgroundProcesses hook skipped: ${it.message}")
        }
    }

    // ── AppStandbyController ─────────────────────────────────────────────────

    private fun hookAppStandbyController(classLoader: ClassLoader) {
        runCatching {
            val owner = Class.forName("com.android.server.usage.AppStandbyController", false, classLoader)
            KeepAliveHookTargets.standbyBucket.forEach { target ->
                hookStandbyBucketTarget(owner, target)
            }
            hookIdleEntry(owner, KeepAliveHookTargets.appIdle)
            hookIdleEntry(owner, KeepAliveHookTargets.forceIdle)
        }.onFailure {
            Log.w(TAG, "failed to hook AppStandbyController: ${it.message}")
        }
    }

    private fun hookStandbyBucketTarget(owner: Class<*>, target: IndexedHookTarget) {
        val resolved = resolveTarget(target.capability, owner, listOf(target)) ?: return
        val packageIndex = requireNotNull(resolved.target.packageIndex)
        val bucketIndex = requireNotNull(resolved.target.valueIndex)
        hookResolvedMethod(
            owner = owner,
            method = resolved.method,
            hook = object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val packageName = param.args.getOrNull(packageIndex) as? String ?: return
                    val currentBucket = param.args.getOrNull(bucketIndex) as? Int ?: return
                    val flags = currentFlags()
                    val targetBucket = KeepAlivePolicy.desiredStandbyBucket(
                        enabled = flags.ready,
                        target = flags.standbyBypass,
                        targetPackage = TARGET_PACKAGE,
                        packageName = packageName,
                        currentBucket = currentBucket,
                    ) ?: return
                    param.args[bucketIndex] = targetBucket
                    logRateLimited(
                        "standby_bucket",
                        "promoted $TARGET_PACKAGE standby bucket to ACTIVE from $currentBucket",
                    )
                }
            },
        )
    }

    private fun hookIdleEntry(owner: Class<*>, targets: List<IndexedHookTarget>) {
        val capability = targets.single().capability
        val resolved = resolveTarget(capability, owner, targets) ?: return
        val packageIndex = requireNotNull(resolved.target.packageIndex)
        val idleIndex = requireNotNull(resolved.target.valueIndex)
        hookResolvedMethod(
            owner = owner,
            method = resolved.method,
            hook = object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val packageName = param.args.getOrNull(packageIndex) as? String ?: return
                    val idle = param.args.getOrNull(idleIndex) as? Boolean ?: return
                    val flags = currentFlags()
                    val targetIdle = KeepAlivePolicy.desiredIdleState(
                        enabled = flags.ready,
                        target = flags.standbyBypass,
                        targetPackage = TARGET_PACKAGE,
                        packageName = packageName,
                        idle = idle,
                    ) ?: return
                    param.args[idleIndex] = targetIdle
                    logRateLimited("${capability}_idle", "kept $TARGET_PACKAGE out of forced app idle")
                }
            },
        )
    }

    // ── Shared helpers ───────────────────────────────────────────────────────

    private fun resolveTarget(
        capability: KeepAliveCapability,
        owner: Class<*>,
        targets: List<IndexedHookTarget>,
    ): MethodResolution.Resolved<Method>? {
        return when (val resolution = KeepAliveHookTargets.resolve(owner, targets)) {
            is MethodResolution.Resolved<Method> -> {
                resolution.method.isAccessible = true
                XposedBridge.log("$TAG: hook $capability installed ${KeepAliveHookTargets.describe(resolution.target)}")
                resolution
            }
            MethodResolution.Missing -> {
                Log.d(TAG, "hook $capability unavailable: exact descriptor missing on ${owner.name}")
                null
            }
            is MethodResolution.Ambiguous<*> -> {
                Log.w(TAG, "hook $capability unavailable: ${resolution.candidates.size} descriptors matched")
                null
            }
        }
    }

    private fun hookResolvedMethod(owner: Class<*>, method: Method, hook: XC_MethodHook) {
        val paramTypes = method.parameterTypes
        val paramsAndCallback = Array<Any>(paramTypes.size + 1) { index ->
            if (index < paramTypes.size) paramTypes[index] else hook
        }
        XposedHelpers.findAndHookMethod(owner, method.name, *paramsAndCallback)
    }

    private fun logRateLimited(key: String, message: String) {
        val now = System.currentTimeMillis()
        val previous = lastLogAt.put(key, now)
        if (previous == null || now - previous >= LOG_INTERVAL_MS) {
            XposedBridge.log("$TAG: $message")
        }
    }
}
