package org.traccar.client.xposed

import android.content.SharedPreferences
import android.util.Log
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.HotReloadedParam
import io.github.libxposed.api.XposedModuleInterface.HotReloadingParam
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import io.github.libxposed.api.XposedModuleInterface.SystemServerStartingParam
import java.lang.reflect.Executable
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Traccar Client 现代 LibXposed API 102 系统级保活核心入口（对齐 xinyi-relay 规范）。
 *
 * 在 system_server 中挂载以下保活能力：
 * - OOM_APPLY: 兼容 Android 17 (psc.OomAdjuster) 与传统 OomAdjuster.applyOomAdjLSP
 * - KILL_GUARD: ProcessRecord.killLocked 活体映射校验 + 仅拦截自动杀进程 (reason=13)
 * - PACKAGE_KILL_GUARD: ProcessList.killPackageProcessesLSP 拦截 MIUI/HyperOS 后台清理
 * - STANDBY_BUCKET / STANDBY_IDLE / STANDBY_FORCE_IDLE: AppStandbyController 多重载精确匹配
 * - 兼容兜底: ActivityManagerService.killBackgroundProcesses
 *
 * 开关状态通过 LibXposed 原生 RemotePreferences (getRemotePreferences) 实时同步。
 */
class TraccarXposedEntry : XposedModule {

    @Suppress("unused", "UnusedParameter")
    constructor(xposed: XposedInterface, loadedParam: ModuleLoadedParam) : super()
    constructor() : super()

    private val platform = KeepAlivePlatformAdapter(TARGET_PACKAGE)
    private val lastLogAt = ConcurrentHashMap<String, Long>()
    private val systemHooksInstalled = AtomicBoolean(false)
    private val pendingOldHooksById = ConcurrentHashMap<String, XposedInterface.HookHandle>()

    @Volatile
    private var processName: String = "unknown"

    @Volatile
    private var cachedRemotePrefs: SharedPreferences? = null

    @Volatile
    private var remotePrefsInitAttempted: Boolean = false

    companion object {
        private const val TAG = "TraccarXposed"
        private const val MIN_LIBXPOSED_API_VERSION = 102
        const val TARGET_PACKAGE = "org.traccar.client"
        const val REMOTE_PREFS_GROUP = "traccar_keepalive"
        const val KEY_XPOSED_OOM_ADJ = "xposed_oom_adj"
        const val KEY_XPOSED_ANTI_KILL = "xposed_anti_kill"
        const val KEY_XPOSED_STANDBY_BYPASS = "xposed_standby_bypass"
        const val KEY_XPOSED_ANTI_FREEZE = "xposed_anti_freeze"

        private const val LOG_INTERVAL_MS = 60_000L

        private val SYSTEM_PACKAGES = setOf("android", "system")
        private val SYSTEM_PROCESSES = setOf("system", "android", "system_server")
    }

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        if (apiVersion < MIN_LIBXPOSED_API_VERSION) return
        processName = if (param.isSystemServer) "android" else param.processName
        logInfo("onModuleLoaded api=$apiVersion process=$processName framework=$frameworkName($frameworkVersionCode)")
    }

    override fun onSystemServerStarting(param: SystemServerStartingParam) {
        if (apiVersion < MIN_LIBXPOSED_API_VERSION) return
        if (systemHooksInstalled.compareAndSet(false, true)) {
            installSystemServerHooks(param.classLoader)
        }
    }

    override fun onPackageLoaded(param: PackageLoadedParam) {
        if (apiVersion < MIN_LIBXPOSED_API_VERSION) return
        if (param.packageName !in SYSTEM_PACKAGES) return
        if (processName !in SYSTEM_PROCESSES) return
        val cl = runCatching {
            param.javaClass.getMethod("getDefaultClassLoader").invoke(param) as? ClassLoader
        }.getOrNull() ?: return
        if (systemHooksInstalled.compareAndSet(false, true)) {
            installSystemServerHooks(cl)
        }
    }

    override fun onPackageReady(param: PackageReadyParam) {
        if (apiVersion < MIN_LIBXPOSED_API_VERSION) return
        if (param.packageName !in SYSTEM_PACKAGES) return
        if (processName !in SYSTEM_PROCESSES) return
        if (systemHooksInstalled.compareAndSet(false, true)) {
            installSystemServerHooks(param.classLoader)
        }
    }

    override fun onHotReloading(param: HotReloadingParam): Boolean {
        return true
    }

    override fun onHotReloaded(param: HotReloadedParam) {
        if (apiVersion < MIN_LIBXPOSED_API_VERSION) return
        @Suppress("USELESS_ELVIS")
        val oldHandles = param.oldHookHandles ?: emptyList()
        pendingOldHooksById.clear()
        oldHandles.forEach { handle ->
            handle.id?.takeIf { it.isNotBlank() }?.let { id ->
                pendingOldHooksById[id] = handle
            }
        }
        val classLoader = resolveSystemServerClassLoader(oldHandles)
        if (classLoader != null) {
            systemHooksInstalled.set(true)
            installSystemServerHooks(classLoader)
        }
        pendingOldHooksById.values.forEach { stale ->
            runCatching { stale.unhook() }
        }
        pendingOldHooksById.clear()
        logInfo("onHotReloaded completed")
    }

    private fun resolveSystemServerClassLoader(oldHandles: List<XposedInterface.HookHandle>): ClassLoader? {
        oldHandles.firstNotNullOfOrNull { handle ->
            runCatching { handle.executable.declaringClass.classLoader }.getOrNull()
        }?.let { return it }
        return runCatching {
            Class.forName("com.android.server.am.ActivityManagerService").classLoader
        }.getOrNull()
    }

    private fun currentFlags(): KeepAliveFlags {
        val prefs = getOrCreateRemotePrefs()
        if (prefs == null) {
            return KeepAliveFlags(
                ready = true,
                oomAdj = true,
                antiKill = true,
                standbyBypass = true,
                antiFreeze = true,
            )
        }
        return runCatching {
            KeepAliveFlags(
                ready = true,
                oomAdj = prefs.getBoolean(KEY_XPOSED_OOM_ADJ, true),
                antiKill = prefs.getBoolean(KEY_XPOSED_ANTI_KILL, true),
                standbyBypass = prefs.getBoolean(KEY_XPOSED_STANDBY_BYPASS, true),
                antiFreeze = prefs.getBoolean(KEY_XPOSED_ANTI_FREEZE, true),
            )
        }.getOrElse { error ->
            logRateLimited("prefs_read_err", "remote prefs read fallback: ${error.message}")
            KeepAliveFlags(ready = true, oomAdj = true, antiKill = true, standbyBypass = true, antiFreeze = true)
        }
    }

    private fun getOrCreateRemotePrefs(): SharedPreferences? {
        if (remotePrefsInitAttempted) return cachedRemotePrefs
        remotePrefsInitAttempted = true
        cachedRemotePrefs = runCatching {
            getRemotePreferences(REMOTE_PREFS_GROUP)
        }.onFailure { error ->
            logWarn("getRemotePreferences unavailable: ${error.message}")
        }.getOrNull()
        return cachedRemotePrefs
    }

    private fun installSystemServerHooks(classLoader: ClassLoader) {
        logInfo("loading in system_server; target=$TARGET_PACKAGE")
        hookOomAdjuster(classLoader)
        hookKillProcess(classLoader)
        hookPackageKill(classLoader)
        hookKillBackgroundProcessesFallback(classLoader)
        hookAppStandbyController(classLoader)
        hookCachedAppFreeze(classLoader)
        hookColorOsHansFreeze(classLoader)
    }

    // ── OomAdjuster ──────────────────────────────────────────────────────────

    private fun hookOomAdjuster(classLoader: ClassLoader) {
        val owner = resolveOomOwner(classLoader) ?: run {
            logWarn("skip OOM_APPLY: no supported OomAdjuster target")
            return
        }
        val targets = KeepAliveHookTargets.oomApply.filter { it.shape.owner == owner.name }
        val resolved = resolveTarget(KeepAliveCapability.OOM_APPLY, owner, targets) ?: return
        installHook("traccar:oom_apply", resolved.method) { chain ->
            val record = chain.args.getOrNull(0)
            if (record != null && platform.adjustOomAdj(record, currentFlags())) {
                logRateLimited("oom_adjust", "updated OomAdjuster process state for $TARGET_PACKAGE")
            }
            chain.proceed()
        }
    }

    private fun resolveOomOwner(classLoader: ClassLoader): Class<*>? {
        return KeepAliveHookTargets.oomApplyOwners.firstNotNullOfOrNull { className ->
            runCatching { Class.forName(className, false, classLoader) }.getOrNull()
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
            installHook("traccar:kill_guard", resolved.method) { chain ->
                val record = chain.thisObject
                val flags = currentFlags()
                if (record != null && flags.ready && flags.antiKill) {
                    val mappings = platform.activeRecordMappings(record)
                    val reason = chain.args.getOrNull(reasonIndex) as? Int
                    val subReason = chain.args.getOrNull(subReasonIndex) as? Int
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
                        logRateLimited(
                            "kill_guard",
                            "suppressed automatic kill for $TARGET_PACKAGE reason=$reason subReason=$subReason",
                        )
                        return@installHook null
                    }
                }
                chain.proceed()
            }
        }.onFailure {
            logWarn("failed to hook ProcessRecord.killLocked: ${it.message}")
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
            installHook("traccar:package_kill_guard", resolved.method) { chain ->
                val flags = currentFlags()
                if (flags.ready && flags.antiKill) {
                    val packageName = chain.args.getOrNull(packageIndex) as? String
                    val reason = chain.args.getOrNull(reasonIndex) as? Int
                    val subReason = chain.args.getOrNull(subReasonIndex) as? Int
                    if (
                        KeepAlivePolicy.shouldSuppressPackageKill(
                            enabled = flags.ready,
                            target = flags.antiKill,
                            targetPackage = TARGET_PACKAGE,
                            packageName = packageName,
                            reason = reason,
                            subReason = subReason,
                            callerWillRestart = chain.args.getOrNull(4) as? Boolean,
                            doit = chain.args.getOrNull(6) as? Boolean,
                            evenPersistent = chain.args.getOrNull(7) as? Boolean,
                            setRemoved = chain.args.getOrNull(8) as? Boolean,
                            uninstalling = chain.args.getOrNull(9) as? Boolean,
                        )
                    ) {
                        logRateLimited(
                            "package_kill_guard",
                            "suppressed automatic package kill for $TARGET_PACKAGE reason=$reason subReason=$subReason",
                        )
                        return@installHook false
                    }
                }
                chain.proceed()
            }
        }.onFailure {
            logWarn("failed to hook ProcessList.killPackageProcessesLSP: ${it.message}")
        }
    }

    // ── AMS.killBackgroundProcesses fallback ─────────────────────────────────

    private fun hookKillBackgroundProcessesFallback(classLoader: ClassLoader) {
        runCatching {
            val owner = Class.forName("com.android.server.am.ActivityManagerService", false, classLoader)
            val method = owner.declaredMethods.firstOrNull {
                it.name == "killBackgroundProcesses" &&
                    it.parameterTypes.contentEquals(arrayOf(String::class.java, Int::class.javaPrimitiveType))
            } ?: return
            installHook("traccar:kill_bg_fallback", method) { chain ->
                val flags = currentFlags()
                if (flags.ready && flags.antiKill) {
                    val pkg = chain.args.getOrNull(0) as? String
                    if (pkg == TARGET_PACKAGE) {
                        logRateLimited(
                            "kill_bg_fallback",
                            "intercepted AMS.killBackgroundProcesses for $TARGET_PACKAGE",
                        )
                        return@installHook null
                    }
                }
                chain.proceed()
            }
        }.onFailure {
            logWarn("killBackgroundProcesses hook skipped: ${it.message}")
        }
    }

    // ── AppStandbyController ─────────────────────────────────────────────────

    private fun hookAppStandbyController(classLoader: ClassLoader) {
        runCatching {
            val owner = Class.forName("com.android.server.usage.AppStandbyController", false, classLoader)
            KeepAliveHookTargets.standbyBucket.forEachIndexed { idx, target ->
                hookStandbyBucketTarget(owner, target, idx)
            }
            hookIdleEntry(owner, KeepAliveHookTargets.appIdle, "traccar:standby_idle")
            hookIdleEntry(owner, KeepAliveHookTargets.forceIdle, "traccar:standby_force_idle")
        }.onFailure {
            logWarn("failed to hook AppStandbyController: ${it.message}")
        }
    }

    private fun hookStandbyBucketTarget(owner: Class<*>, target: IndexedHookTarget, index: Int) {
        val resolved = resolveTarget(target.capability, owner, listOf(target)) ?: return
        val packageIndex = requireNotNull(resolved.target.packageIndex)
        val bucketIndex = requireNotNull(resolved.target.valueIndex)
        installHook("traccar:standby_bucket_$index", resolved.method) { chain ->
            val packageName = chain.args.getOrNull(packageIndex) as? String
            val currentBucket = chain.args.getOrNull(bucketIndex) as? Int
            if (packageName != null && currentBucket != null) {
                val flags = currentFlags()
                val targetBucket = KeepAlivePolicy.desiredStandbyBucket(
                    enabled = flags.ready,
                    target = flags.standbyBypass,
                    targetPackage = TARGET_PACKAGE,
                    packageName = packageName,
                    currentBucket = currentBucket,
                )
                if (targetBucket != null) {
                    val updatedArgs = chain.args.toTypedArray()
                    updatedArgs[bucketIndex] = targetBucket
                    logRateLimited(
                        "standby_bucket",
                        "promoted $TARGET_PACKAGE standby bucket to ACTIVE from $currentBucket",
                    )
                    return@installHook chain.proceed(updatedArgs)
                }
            }
            chain.proceed()
        }
    }

    private fun hookIdleEntry(owner: Class<*>, targets: List<IndexedHookTarget>, hookId: String) {
        val capability = targets.single().capability
        val resolved = resolveTarget(capability, owner, targets) ?: return
        val packageIndex = requireNotNull(resolved.target.packageIndex)
        val idleIndex = requireNotNull(resolved.target.valueIndex)
        installHook(hookId, resolved.method) { chain ->
            val packageName = chain.args.getOrNull(packageIndex) as? String
            val idle = chain.args.getOrNull(idleIndex) as? Boolean
            if (packageName != null && idle != null) {
                val flags = currentFlags()
                val targetIdle = KeepAlivePolicy.desiredIdleState(
                    enabled = flags.ready,
                    target = flags.standbyBypass,
                    targetPackage = TARGET_PACKAGE,
                    packageName = packageName,
                    idle = idle,
                )
                if (targetIdle != null) {
                    val updatedArgs = chain.args.toTypedArray()
                    updatedArgs[idleIndex] = targetIdle
                    logRateLimited("${capability}_idle", "kept $TARGET_PACKAGE out of forced app idle")
                    return@installHook chain.proceed(updatedArgs)
                }
            }
            chain.proceed()
        }
    }

    // ── Anti-Freeze (AOSP CachedAppOptimizer + ColorOS HANS) ────────────────

    private fun hookCachedAppFreeze(classLoader: ClassLoader) {
        runCatching {
            val owner = Class.forName("com.android.server.am.CachedAppOptimizer", false, classLoader)
            val resolved = resolveTarget(
                KeepAliveCapability.CACHED_FREEZE_GUARD,
                owner,
                KeepAliveHookTargets.cachedAppFreeze,
            ) ?: return
            val processIndex = requireNotNull(resolved.target.packageIndex)
            installHook("traccar:cached_freeze_guard", resolved.method) { chain ->
                val record = chain.args.getOrNull(processIndex)
                val flags = currentFlags()
                if (record != null) {
                    val procName = platform.processName(record)
                    if (
                        KeepAlivePolicy.shouldSuppressFreeze(
                            enabled = flags.ready,
                            target = flags.antiFreeze,
                            targetPackage = TARGET_PACKAGE,
                            packageName = procName,
                        )
                    ) {
                        logRateLimited(
                            "cached_freeze_guard",
                            "suppressed AOSP CachedAppOptimizer freeze for $TARGET_PACKAGE",
                        )
                        return@installHook null
                    }
                }
                chain.proceed()
            }
        }.onFailure {
            logWarn("CachedAppOptimizer freeze hook skipped: ${it.message}")
        }
    }

    private fun hookColorOsHansFreeze(classLoader: ClassLoader) {
        // ColorOS HANS classes exist only on ColorOS / OxygenOS / RealmeUI devices; skip silently elsewhere.
        runCatching {
            val hansCgroup = runCatching {
                Class.forName(KeepAliveHookTargets.HANS_CGROUP, false, classLoader)
            }.getOrNull()
            if (hansCgroup != null) {
                resolveTarget(
                    KeepAliveCapability.HANS_FREEZE_GUARD,
                    hansCgroup,
                    KeepAliveHookTargets.hansCgroupFreezeByPkg,
                )?.let { resolved ->
                    val pkgIdx = requireNotNull(resolved.target.packageIndex)
                    installHook("traccar:hans_cgroup_freeze_pkg", resolved.method) { chain ->
                        val hansPkg = chain.args.getOrNull(pkgIdx)
                        val flags = currentFlags()
                        if (hansPkg != null) {
                            val pkgName = platform.hansPackageName(hansPkg)
                            if (
                                KeepAlivePolicy.shouldSuppressFreeze(
                                    enabled = flags.ready,
                                    target = flags.antiFreeze,
                                    targetPackage = TARGET_PACKAGE,
                                    packageName = pkgName,
                                )
                            ) {
                                logRateLimited(
                                    "hans_freeze_pkg",
                                    "suppressed ColorOS HansCGroup freeze for $TARGET_PACKAGE",
                                )
                                return@installHook false
                            }
                        }
                        chain.proceed()
                    }
                }

                resolveTarget(
                    KeepAliveCapability.HANS_FREEZE_GUARD,
                    hansCgroup,
                    KeepAliveHookTargets.hansCgroupFreezeByName,
                )?.let { resolved ->
                    val pkgIdx = requireNotNull(resolved.target.packageIndex)
                    installHook("traccar:hans_cgroup_freeze_name", resolved.method) { chain ->
                        val pkgName = chain.args.getOrNull(pkgIdx) as? String
                        val flags = currentFlags()
                        if (
                            KeepAlivePolicy.shouldSuppressFreeze(
                                enabled = flags.ready,
                                target = flags.antiFreeze,
                                targetPackage = TARGET_PACKAGE,
                                packageName = pkgName,
                            )
                        ) {
                            logRateLimited(
                                "hans_freeze_name",
                                "suppressed ColorOS HansCGroup freeze (by name) for $TARGET_PACKAGE",
                            )
                            return@installHook false
                        }
                        chain.proceed()
                    }
                }
            }
        }.onFailure {
            logWarn("ColorOS HansCGroup hook skipped: ${it.message}")
        }

        runCatching {
            val hansImportance = runCatching {
                Class.forName(KeepAliveHookTargets.HANS_IMPORTANCE, false, classLoader)
            }.getOrNull() ?: return
            KeepAliveHookTargets.hansImportance.forEachIndexed { idx, target ->
                val resolved = resolveTarget(target.capability, hansImportance, listOf(target)) ?: return@forEachIndexed
                val pkgIdx = requireNotNull(resolved.target.packageIndex)
                installHook("traccar:hans_importance_$idx", resolved.method) { chain ->
                    val hansPkg = chain.args.getOrNull(pkgIdx)
                    val flags = currentFlags()
                    if (hansPkg != null) {
                        val pkgName = platform.hansPackageName(hansPkg)
                        if (
                            KeepAlivePolicy.shouldSuppressFreeze(
                                enabled = flags.ready,
                                target = flags.antiFreeze,
                                targetPackage = TARGET_PACKAGE,
                                packageName = pkgName,
                            )
                        ) {
                            logRateLimited(
                                "hans_importance",
                                "marked $TARGET_PACKAGE important in ColorOS OplusHansImportance",
                            )
                            return@installHook true
                        }
                    }
                    chain.proceed()
                }
            }
        }.onFailure {
            logWarn("ColorOS OplusHansImportance hook skipped: ${it.message}")
        }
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
                logInfo("hook $capability installed ${KeepAliveHookTargets.describe(resolution.target)}")
                resolution
            }
            MethodResolution.Missing -> null
            is MethodResolution.Ambiguous<*> -> {
                logWarn("hook $capability unavailable: ${resolution.candidates.size} descriptors matched")
                null
            }
        }
    }

    private fun installHook(
        hookId: String,
        method: Method,
        block: (XposedInterface.Chain) -> Any?,
    ) {
        if (Modifier.isAbstract(method.modifiers) || Modifier.isNative(method.modifiers)) return
        method.isAccessible = true
        val hooker = object : XposedInterface.Hooker {
            override fun intercept(chain: XposedInterface.Chain): Any? = block(chain)
        }
        val executable: Executable = method
        val oldHandle = pendingOldHooksById.remove(hookId)
        if (oldHandle != null) {
            oldHandle.replaceHook(hooker)
        } else {
            hook(executable).setId(hookId).intercept(hooker)
        }
    }

    private fun logInfo(message: String) {
        runCatching { log(Log.INFO, TAG, message) }
            .onFailure { Log.i(TAG, message) }
    }

    private fun logWarn(message: String) {
        runCatching { log(Log.WARN, TAG, message) }
            .onFailure { Log.w(TAG, message) }
    }

    private fun logRateLimited(key: String, message: String) {
        val now = System.currentTimeMillis()
        val previous = lastLogAt.put(key, now)
        if (previous == null || now - previous >= LOG_INTERVAL_MS) {
            logInfo(message)
        }
    }
}
