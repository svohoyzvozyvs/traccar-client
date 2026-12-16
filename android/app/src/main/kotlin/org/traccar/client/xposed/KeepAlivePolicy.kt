package org.traccar.client.xposed

/**
 * Runtime snapshot of the Xposed keep-alive switches.
 * Ported from xinyi-relay / magisk-xposed-kit keepalive module.
 */
data class KeepAliveFlags(
    val ready: Boolean = false,
    val oomAdj: Boolean = false,
    val antiKill: Boolean = false,
    val standbyBypass: Boolean = false,
    val antiFreeze: Boolean = false,
)

/** Hook capabilities installed inside system_server. */
enum class KeepAliveCapability {
    /** Promote the target's oom_adj to foreground. */
    OOM_APPLY,

    /** Suppress an automatic kill of the target process record. */
    KILL_GUARD,

    /** Suppress an automatic package-wide kill of the target. */
    PACKAGE_KILL_GUARD,

    /** Promote the target's standby bucket out of the restricted set. */
    STANDBY_BUCKET,

    /** Keep the target out of forced app idle. */
    STANDBY_IDLE,

    /** Keep the target out of forced idle state. */
    STANDBY_FORCE_IDLE,

    /** Suppress AOSP CachedAppOptimizer cgroup freezing for the target. */
    CACHED_FREEZE_GUARD,

    /** Suppress ColorOS HANS HansCGroup freezing for the target. */
    HANS_FREEZE_GUARD,

    /** Report the target as important to ColorOS OplusHansImportance. */
    HANS_IMPORTANCE_GUARD,
}

/**
 * Pure keep-alive decision policy ported from xinyi-relay / magisk-xposed-kit.
 */
object KeepAlivePolicy {
    const val FOREGROUND_APP_ADJ = 0
    const val STANDBY_BUCKET_ACTIVE = 10

    /** Framework's "automatic kill" reason; only these are candidates for suppression. */
    private const val AUTOMATIC_KILL_REASON = 13
    private val restrictedBuckets = setOf(20, 30, 40, 45, 50)
    private val automaticKillSubReasons = setOf(2, 3, 4, 6, 15, 18)

    /** Desired oom_adj for [processName], or null when no override applies. */
    fun desiredOomAdj(
        enabled: Boolean,
        target: Boolean,
        targetProcess: String,
        processName: String?,
        currentAdj: Int,
    ): Int? = FOREGROUND_APP_ADJ.takeIf {
        enabled && target && processName == targetProcess && currentAdj > FOREGROUND_APP_ADJ
    }

    /**
     * Desired standby bucket for [packageName], or null when no override applies.
     * Only restricted buckets are promoted so EXEMPTED apps are never demoted.
     */
    fun desiredStandbyBucket(
        enabled: Boolean,
        target: Boolean,
        targetPackage: String,
        packageName: String?,
        currentBucket: Int,
    ): Int? = STANDBY_BUCKET_ACTIVE.takeIf {
        enabled && target && packageName == targetPackage && currentBucket in restrictedBuckets
    }

    /** Desired idle state for [packageName], or null when no override applies. */
    fun desiredIdleState(
        enabled: Boolean,
        target: Boolean,
        targetPackage: String,
        packageName: String?,
        idle: Boolean,
    ): Boolean? = false.takeIf {
        enabled && target && packageName == targetPackage && idle
    }

    /**
     * True when an automatic kill of [processName] should be suppressed.
     * Both [nameMapping] and [pidMapping] must confirm this is the live ProcessRecord.
     */
    fun shouldSuppressKill(
        enabled: Boolean,
        target: Boolean,
        targetProcess: String,
        processName: String?,
        reason: Int?,
        subReason: Int?,
        nameMapping: Boolean,
        pidMapping: Boolean,
    ): Boolean = enabled && target &&
        processName == targetProcess &&
        reason == AUTOMATIC_KILL_REASON &&
        subReason in automaticKillSubReasons &&
        nameMapping &&
        pidMapping

    /** True when an automatic package-wide kill of [packageName] should be suppressed. */
    fun shouldSuppressPackageKill(
        enabled: Boolean,
        target: Boolean,
        targetPackage: String,
        packageName: String?,
        reason: Int?,
        subReason: Int?,
        callerWillRestart: Boolean?,
        doit: Boolean?,
        evenPersistent: Boolean?,
        setRemoved: Boolean?,
        uninstalling: Boolean?,
    ): Boolean = enabled && target &&
        packageName == targetPackage &&
        reason == AUTOMATIC_KILL_REASON &&
        subReason in automaticKillSubReasons &&
        callerWillRestart == false &&
        doit == true &&
        evenPersistent == false &&
        setRemoved == false &&
        uninstalling == false

    /** True when freezing of [packageName] (AOSP CachedAppOptimizer or OEM HANS) should be suppressed. */
    fun shouldSuppressFreeze(
        enabled: Boolean,
        target: Boolean,
        targetPackage: String,
        packageName: String?,
    ): Boolean = enabled && target && packageName == targetPackage
}
