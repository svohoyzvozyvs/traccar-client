package org.traccar.client.xposed

import java.lang.reflect.Field

/** Field values read off a live ProcessRecord to ensure stale records are never spared. */
data class ActiveRecordMappings(
    val processName: String?,
    val nameCurrent: Boolean,
    val pidCurrent: Boolean,
)

/**
 * Pure reflective bridge between the LibXposed keep-alive hook and Android framework ProcessRecord.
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
        val state = runCatching { getObjectField(record, "mState") }.getOrNull()
        val stateOwner = state ?: record
        val currentAdj = getIntField(stateOwner, "mCurAdj") ?: return@runCatching false
        val desiredAdj = KeepAlivePolicy.desiredOomAdj(
            enabled = flags.ready,
            target = flags.oomAdj,
            targetProcess = targetProcess,
            processName = processName,
            currentAdj = currentAdj,
        ) ?: return@runCatching false
        setIntField(stateOwner, "mCurAdj", desiredAdj)
    }.getOrDefault(false)

    fun activeRecordMappings(record: Any): ActiveRecordMappings {
        return runCatching {
            val processName = processName(record)
            val uid = getIntField(record, "uid") ?: return@runCatching ActiveRecordMappings(processName, false, false)
            val pid = getIntField(record, "mPid") ?: return@runCatching ActiveRecordMappings(processName, false, false)
            val service = getObjectField(record, "mService")
            if (processName == null || pid <= 0 || service == null) {
                return@runCatching ActiveRecordMappings(processName, false, false)
            }
            val nameCurrent = currentRecordByName(service, processName, uid) === record
            val pidCurrent = currentRecordByPid(service, pid) === record
            ActiveRecordMappings(processName, nameCurrent, pidCurrent)
        }.getOrElse { ActiveRecordMappings(processName(record), false, false) }
    }

    fun processName(record: Any): String? = runCatching {
        getObjectField(record, "processName") as? String
    }.getOrNull()

    /** Reads the package name from a ColorOS OplusHansPackage instance safely. */
    fun hansPackageName(hansPkg: Any): String? = runCatching {
        (getObjectField(hansPkg, "pkgName") as? String)?.takeIf { it.isNotBlank() }
            ?: hansPkg.javaClass.methods
                .firstOrNull { it.name == "getPkgName" && it.parameterTypes.isEmpty() }
                ?.invoke(hansPkg) as? String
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
        val pidMap = getObjectField(service, "mPidsSelfLocked") ?: return null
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

    private fun findField(clazz: Class<*>, name: String): Field? {
        var current: Class<*>? = clazz
        while (current != null) {
            val field = runCatching { current.getDeclaredField(name) }.getOrNull()
            if (field != null) {
                field.isAccessible = true
                return field
            }
            current = current.superclass
        }
        return null
    }

    private fun getObjectField(target: Any, name: String): Any? {
        val field = findField(target.javaClass, name) ?: return null
        return field.get(target)
    }

    private fun getIntField(target: Any, name: String): Int? {
        val field = findField(target.javaClass, name) ?: return null
        return field.getInt(target)
    }

    private fun setIntField(target: Any, name: String, value: Int): Boolean {
        val field = findField(target.javaClass, name) ?: return false
        field.setInt(target, value)
        return true
    }
}
