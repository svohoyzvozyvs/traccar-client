package org.traccar.client.xposed

import java.lang.reflect.Method

/** Exact descriptor of a framework method to hook. */
data class MethodShape(
    val owner: String,
    val name: String,
    val parameterTypes: List<String>,
    val returnType: String,
)

/** One hook target plus the argument indexes the hook reads. */
data class IndexedHookTarget(
    val capability: KeepAliveCapability,
    val shape: MethodShape,
    val packageIndex: Int? = null,
    val valueIndex: Int? = null,
    val secondaryValueIndex: Int? = null,
)

/** Outcome of matching [IndexedHookTarget] descriptors against a resolved owner class. */
sealed class MethodResolution<out M : Any> {
    data class Resolved<M : Any>(val target: IndexedHookTarget, val method: M) : MethodResolution<M>()
    data object Missing : MethodResolution<Nothing>()
    data class Ambiguous<M : Any>(val candidates: List<Resolved<M>>) : MethodResolution<Nothing>()
}

fun <M : Any> resolveTargets(
    targets: List<IndexedHookTarget>,
    candidates: List<M>,
    describe: (M) -> MethodShape,
): MethodResolution<M> {
    val matches = targets.flatMap { target ->
        candidates
            .filter { candidate -> describe(candidate) == target.shape }
            .map { method -> MethodResolution.Resolved(target, method) }
    }
    return when (matches.size) {
        0 -> MethodResolution.Missing
        1 -> matches.single()
        else -> MethodResolution.Ambiguous(matches)
    }
}

/**
 * Exact framework descriptors targeted by the system_server keep-alive hook.
 * Ported from xinyi-relay / magisk-xposed-kit keepalive module.
 */
object KeepAliveHookTargets {
    private const val LEGACY_OOM_ADJUSTER = "com.android.server.am.OomAdjuster"
    private const val MODERN_OOM_ADJUSTER = "com.android.server.am.psc.OomAdjuster"
    private const val MODERN_PROCESS_RECORD = "com.android.server.am.psc.ProcessRecordInternal"
    private const val PROCESS_RECORD = "com.android.server.am.ProcessRecord"
    private const val PROCESS_LIST = "com.android.server.am.ProcessList"
    private const val APP_STANDBY_CONTROLLER = "com.android.server.usage.AppStandbyController"

    /** Ordered OomAdjuster owners: the Android 17 psc layout first. */
    val oomApplyOwners = listOf(MODERN_OOM_ADJUSTER, LEGACY_OOM_ADJUSTER)

    val oomApply = listOf(
        IndexedHookTarget(
            capability = KeepAliveCapability.OOM_APPLY,
            shape = MethodShape(
                owner = MODERN_OOM_ADJUSTER,
                name = "applyOomAdjLSP",
                parameterTypes = listOf(MODERN_PROCESS_RECORD, "boolean"),
                returnType = "void",
            ),
        ),
        IndexedHookTarget(
            capability = KeepAliveCapability.OOM_APPLY,
            shape = MethodShape(
                owner = LEGACY_OOM_ADJUSTER,
                name = "applyOomAdjLSP",
                parameterTypes = listOf(PROCESS_RECORD, "boolean", "long", "long"),
                returnType = "boolean",
            ),
        ),
        IndexedHookTarget(
            capability = KeepAliveCapability.OOM_APPLY,
            shape = MethodShape(
                owner = LEGACY_OOM_ADJUSTER,
                name = "applyOomAdjLSP",
                parameterTypes = listOf(PROCESS_RECORD, "boolean", "long", "long", "int", "boolean"),
                returnType = "boolean",
            ),
        ),
        IndexedHookTarget(
            capability = KeepAliveCapability.OOM_APPLY,
            shape = MethodShape(
                owner = LEGACY_OOM_ADJUSTER,
                name = "applyOomAdjLSP",
                parameterTypes = listOf(PROCESS_RECORD, "boolean", "long", "long", "int"),
                returnType = "boolean",
            ),
        ),
    )

    val killLocked = listOf(
        IndexedHookTarget(
            capability = KeepAliveCapability.KILL_GUARD,
            shape = MethodShape(
                owner = PROCESS_RECORD,
                name = "killLocked",
                parameterTypes = listOf("java.lang.String", "java.lang.String", "int", "int", "boolean"),
                returnType = "void",
            ),
            valueIndex = 2,
            secondaryValueIndex = 3,
        ),
        IndexedHookTarget(
            capability = KeepAliveCapability.KILL_GUARD,
            shape = MethodShape(
                owner = PROCESS_RECORD,
                name = "killLocked",
                parameterTypes = listOf(
                    "java.lang.String",
                    "java.lang.String",
                    "int",
                    "int",
                    "android.app.ApplicationExitInfo\$AnrInfo",
                    "boolean",
                    "boolean",
                ),
                returnType = "void",
            ),
            valueIndex = 2,
            secondaryValueIndex = 3,
        ),
        IndexedHookTarget(
            capability = KeepAliveCapability.KILL_GUARD,
            shape = MethodShape(
                owner = PROCESS_RECORD,
                name = "killLocked",
                parameterTypes = listOf(
                    "java.lang.String",
                    "java.lang.String",
                    "int",
                    "int",
                    "boolean",
                    "boolean",
                ),
                returnType = "void",
            ),
            valueIndex = 2,
            secondaryValueIndex = 3,
        ),
    )

    /** API 33+ package-cleanup boundary, before MIUI/HyperOS sends SIGSTOP or removes records. */
    val packageKill = listOf(
        IndexedHookTarget(
            capability = KeepAliveCapability.PACKAGE_KILL_GUARD,
            shape = MethodShape(
                owner = PROCESS_LIST,
                name = "killPackageProcessesLSP",
                parameterTypes = listOf(
                    "java.lang.String",
                    "int",
                    "int",
                    "int",
                    "boolean",
                    "boolean",
                    "boolean",
                    "boolean",
                    "boolean",
                    "boolean",
                    "int",
                    "int",
                    "java.lang.String",
                ),
                returnType = "boolean",
            ),
            packageIndex = 0,
            valueIndex = 10,
            secondaryValueIndex = 11,
        ),
    )

    val standbyBucket = listOf(
        IndexedHookTarget(
            capability = KeepAliveCapability.STANDBY_BUCKET,
            shape = MethodShape(
                owner = APP_STANDBY_CONTROLLER,
                name = "setAppStandbyBucket",
                parameterTypes = listOf("java.lang.String", "int", "int", "int", "int"),
                returnType = "void",
            ),
            packageIndex = 0,
            valueIndex = 1,
        ),
        IndexedHookTarget(
            capability = KeepAliveCapability.STANDBY_BUCKET,
            shape = MethodShape(
                owner = APP_STANDBY_CONTROLLER,
                name = "setAppStandbyBucket",
                parameterTypes = listOf("java.lang.String", "int", "int", "int"),
                returnType = "void",
            ),
            packageIndex = 0,
            valueIndex = 2,
        ),
        IndexedHookTarget(
            capability = KeepAliveCapability.STANDBY_BUCKET,
            shape = MethodShape(
                owner = APP_STANDBY_CONTROLLER,
                name = "setAppStandbyBucket",
                parameterTypes = listOf("java.lang.String", "int", "int", "int", "long", "boolean"),
                returnType = "void",
            ),
            packageIndex = 0,
            valueIndex = 2,
        ),
    )

    val appIdle = listOf(
        IndexedHookTarget(
            capability = KeepAliveCapability.STANDBY_IDLE,
            shape = MethodShape(
                owner = APP_STANDBY_CONTROLLER,
                name = "setAppIdleAsync",
                parameterTypes = listOf("java.lang.String", "boolean", "int"),
                returnType = "void",
            ),
            packageIndex = 0,
            valueIndex = 1,
        ),
    )

    val forceIdle = listOf(
        IndexedHookTarget(
            capability = KeepAliveCapability.STANDBY_FORCE_IDLE,
            shape = MethodShape(
                owner = APP_STANDBY_CONTROLLER,
                name = "forceIdleState",
                parameterTypes = listOf("java.lang.String", "int", "boolean"),
                returnType = "void",
            ),
            packageIndex = 0,
            valueIndex = 2,
        ),
    )

    fun resolve(owner: Class<*>, targets: List<IndexedHookTarget>): MethodResolution<Method> {
        return resolveTargets(
            targets = targets,
            candidates = owner.declaredMethods.toList(),
            describe = { method ->
                MethodShape(
                    owner = method.declaringClass.name,
                    name = method.name,
                    parameterTypes = method.parameterTypes.map { it.name },
                    returnType = method.returnType.name,
                )
            },
        )
    }

    fun describe(target: IndexedHookTarget): String = with(target.shape) {
        "$owner#$name(${parameterTypes.joinToString()})=$returnType"
    }
}
