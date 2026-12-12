package org.traccar.client.xposed

import de.robv.android.xposed.XposedHelpers

/** Field values read off a live ProcessRecord to ensure stale records are never spared. */
data class ActiveRecordMappings(
    val processName: String?,
    val nameCurrent: Boolean,
    val pidCurrent: Boolean,
)

/**
 * Reflective bridge between the Xposed keep-alive hook and Android framework ProcessRecord.
 * All access is guarded so layout changes degrade to "no override" rather than crashing system_server.
 * Ported from xinyi-relay / magisk-xposed-kit keepalive module.
 */
class KeepAlivePlatformAdapter(
    private val targetProcess: String,
) {

    fun adjustOomAdj(record: Any, flags: KeepAliveFlags): Boolean = runCatching {
        val processName = processName(record)
        // Android 17 moved OomAdjuster and ProcessRecordInternal into the psc package and
        // flattened mCurAdj onto the record. Older releases keep mCurAdj inside mState.
        val state = runCatching { XposedHelpers.getObjectField(record, "mState") }.getOrNull()
        val stateOwner = state ?: record
        val currentAdj = XposedHelpers.getIntField(stateOwner, "mCurAdj")
        val desiredAdj = KeepAlivePolicy.desiredOomAdj(
            enabled = flags.ready,
            target = flags.oomAdj,
            targetProcess = targetProcess,
            processName = processName,
            currentAdj = currentAdj,
        ) ?: return@runCatching false
        XposedHelpers.setIntField(stateOwner, "mCurAdj", desiredAdj)
        true
    }.getOrDefault(false)

    fun activeRecordMappings(record: Any): ActiveRecordMappings {
        return runCatching {
            val processName = processName(record)
            val uid = XposedHelpers.getIntField(record, "uid")
            val pid = XposedHelpers.getIntField(record, "mPid")
            val service = XposedHelpers.getObjectField(record, "mService")
            if (processName == null || pid <= 0 || service == null) {
                return@runCatching ActiveRecordMappings(processName, false, false)
            }
            val nameCurrent = currentRecordByName(service, processName, uid) === record
            val pidCurrent = currentRecordByPid(service, pid) === record
            ActiveRecordMappings(processName, nameCurrent, pidCurrent)
        }.getOrElse { ActiveRecordMappings(processName(record), false, false) }
    }

    fun processName(record: Any): String? = runCatching {
        XposedHelpers.getObjectField(record, "processName") as? String
    }.getOrNull()

    private fun currentRecordByName(service: Any, processName: String, uid: Int): Any? {
        val method = service.javaClass.declaredMethods.singleOrNull {
            it.name == "getProcessRecordLocked" &&
                it.parameterTypes.contentEquals(arrayOf(String::class.java, Int::class.javaPrimitiveType))
        } ?: return null
        return runCatching {
            method.isAccessible = true
            method.invoke(service, processName, uid)
        }.getOrNull()
    }

    private fun currentRecordByPid(service: Any, pid: Int): Any? {
        val pidMap = XposedHelpers.getObjectField(service, "mPidsSelfLocked") ?: return null
        val getMethod = pidMap.javaClass.declaredMethods.singleOrNull {
            it.name == "get" && it.parameterTypes.contentEquals(arrayOf(Int::class.javaPrimitiveType))
        } ?: return null
        return synchronized(pidMap) {
            runCatching {
                getMethod.isAccessible = true
                getMethod.invoke(pidMap, pid)
            }.getOrNull()
        }
    }
}
