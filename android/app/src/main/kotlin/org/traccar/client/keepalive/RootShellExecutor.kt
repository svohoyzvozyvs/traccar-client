package org.traccar.client.keepalive

import android.content.Context
import android.os.Process
import android.provider.Settings
import android.util.Log
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Root Shell 执行器，借鉴自 xinyi-relay / magisk-xposed-kit 的 PermissionBridge 与
 * SystemResurrectionCoordinator：
 * - 独立后台线程排空子进程输出 (OutputDrain)，彻底避免管道缓冲写满死锁
 * - 逐条执行白名单命令，单条失败不影响其余指令
 * - 基于冒号精确切分合并无障碍服务列表，杜绝子串误判或覆盖其他已启用服务
 * - 看门狗支持强停 STOPPED 态解除、按配置守护无障碍与自动补锁 OOM -1000
 */
object RootShellExecutor {

    private const val TAG = "TraccarRootShell"
    private const val DEFAULT_TIMEOUT_SEC = 10L
    private const val DRAIN_JOIN_MILLIS = 500L

    data class ShellResult(
        val exitCode: Int,
        val output: String,
    ) {
        val success: Boolean get() = exitCode == 0
    }

    /**
     * 校验当前设备是否具备 Root (su) 提权权限
     */
    fun canUseRoot(): Boolean {
        val result = run("id -u", timeoutSec = 5)
        val usable = result.success && result.output.trim() == "0"
        Log.d(TAG, "canUseRoot check: $usable (exitCode=${result.exitCode}, out='${result.output.trim()}')")
        return usable
    }

    /**
     * 执行指定 Shell 提权命令（带独立 OutputDrain 线程，防止管道阻塞）
     */
    fun run(command: String, timeoutSec: Long = DEFAULT_TIMEOUT_SEC): ShellResult {
        return try {
            val process = ProcessBuilder("su", "-c", command)
                .redirectErrorStream(true)
                .start()
            val drain = OutputDrain(process)
            val completed = process.waitFor(timeoutSec, TimeUnit.SECONDS)
            if (!completed) {
                process.destroy()
                if (process.isAlive) {
                    process.destroyForcibly()
                }
                Log.w(TAG, "Command timed out: $command")
                return ShellResult(exitCode = -2, output = "Timeout")
            }
            val output = drain.await()
            ShellResult(exitCode = process.exitValue(), output = output)
        } catch (e: IOException) {
            Log.w(TAG, "Root execution failed for: $command, err: ${e.message}")
            ShellResult(exitCode = -1, output = e.message ?: "IOException")
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            Log.w(TAG, "Root execution interrupted for: $command")
            ShellResult(exitCode = -1, output = "Interrupted")
        }
    }

    /**
     * 逐条执行命令（参考 PermissionBridge.runRoot），单条命令失败不会跳过后续命令。
     * @return 当且仅当所有命令均以退出码 0 完成时返回 true。
     */
    fun runCommands(commands: List<String>, timeoutSec: Long = DEFAULT_TIMEOUT_SEC): Boolean {
        var allSucceeded = true
        for (command in commands) {
            val res = run(command, timeoutSec = timeoutSec)
            if (!res.success) {
                Log.w(TAG, "Root command failed (${res.exitCode}) for '$command': ${res.output}")
                allSucceeded = false
            }
        }
        return allSucceeded
    }

    /**
     * 将本进程的 Linux OOM Score 锁定为 -1000 (免死金牌)
     */
    fun lockOomScoreAdj(targetPid: Int = Process.myPid()): Boolean {
        val cmd = "echo -1000 > /proc/$targetPid/oom_score_adj 2>/dev/null; cat /proc/$targetPid/oom_score_adj"
        val result = run(cmd)
        val currentScore = result.output.trim()
        val success = result.success && currentScore == "-1000"
        Log.i(TAG, "lockOomScoreAdj pid=$targetPid, score=$currentScore, success=$success")
        return success
    }

    /**
     * 获取当前进程的 OOM Score Adj 值
     */
    fun getOomScoreAdj(targetPid: Int = Process.myPid()): Int? {
        return try {
            val file = File("/proc/$targetPid/oom_score_adj")
            if (file.exists() && file.canRead()) {
                file.readText().trim().toIntOrNull()
            } else {
                val res = run("cat /proc/$targetPid/oom_score_adj", timeoutSec = 2)
                res.output.trim().toIntOrNull()
            }
        } catch (e: Exception) {
            null
        }
    }

    /**
     * 向系统级逐条注入 Doze、AppOps、精确闹钟与 Standby 活跃桶白名单
     */
    fun injectWhitelists(packageName: String): Boolean {
        val commands = listOf(
            "dumpsys deviceidle whitelist +$packageName",
            "cmd appops set $packageName RUN_IN_BACKGROUND allow",
            "cmd appops set $packageName RUN_ANY_IN_BACKGROUND allow",
            "cmd appops set $packageName SCHEDULE_EXACT_ALARM allow",
            "am set-standby-bucket $packageName active",
            "am set-inactive $packageName false",
        )
        val ok = runCommands(commands, timeoutSec = 10)
        unfreezePackage(packageName)
        Log.i(TAG, "injectWhitelists completed: allSucceeded=$ok")
        return ok
    }

    /**
     * 立即检查并解除目标应用所属 cgroup v2（包含父 UID cgroup 与子 PID cgroup）的内核冻结态。
     */
    fun unfreezePackage(packageName: String): Boolean {
        val cmd = """
            APP_PID=$(pidof $packageName)
            [ -z "${'$'}APP_PID" ] && exit 0
            for p in ${'$'}APP_PID; do
                while IFS=: read -r hid ctrl cgpath; do
                    if [ "${'$'}hid" = "0" ] && [ -n "${'$'}cgpath" ] && [ "${'$'}cgpath" != "/" ]; then
                        PID_CG="/sys/fs/cgroup${'$'}cgpath"
                        UID_CG="${'$'}{PID_CG%/*}"
                        if [ -n "${'$'}UID_CG" ] && [ "${'$'}UID_CG" != "/sys/fs/cgroup" ] && [ "${'$'}UID_CG" != "/sys/fs/cgroup/apps" ]; then
                            [ -f "${'$'}UID_CG/cgroup.freeze" ] && echo 0 > "${'$'}UID_CG/cgroup.freeze" 2>/dev/null
                        fi
                        [ -f "${'$'}PID_CG/cgroup.freeze" ] && echo 0 > "${'$'}PID_CG/cgroup.freeze" 2>/dev/null
                    fi
                done < "/proc/${'$'}p/cgroup"
            done
        """.trimIndent()
        val res = run(cmd, timeoutSec = 5)
        Log.i(TAG, "unfreezePackage($packageName): success=${res.success}")
        return res.success
    }

    /**
     * 构造独立 Root 看门狗脚本内容（包含 cgroup v2 自动解冻、OOM -1000 锁与强停拉起）。
     */
    internal fun buildWatchdogScript(
        packageName: String,
        intervalSeconds: Int = 30,
        guardAccessibility: Boolean = false,
        lockOom: Boolean = false,
    ): String {
        val serviceComponent = "$packageName/org.traccar.client.keepalive.TraccarAccessibilityService"
        val shortComponent = "$packageName/.keepalive.TraccarAccessibilityService"
        val guardA11yFlag = if (guardAccessibility) "1" else "0"
        val lockOomFlag = if (lockOom) "1" else "0"

        return """
            #!/system/bin/sh
            # WATCHDOG_VERSION=2
            GUARD_A11Y=$guardA11yFlag
            LOCK_OOM=$lockOomFlag

            unfreeze_cgroup() {
                CG_DIR="${'$'}1"
                [ -z "${'$'}CG_DIR" ] && return 1
                FREEZE_FILE="${'$'}CG_DIR/cgroup.freeze"
                EVENTS_FILE="${'$'}CG_DIR/cgroup.events"
                NEED_UNFREEZE=0
                if [ -f "${'$'}FREEZE_FILE" ]; then
                    CUR=$(cat "${'$'}FREEZE_FILE" 2>/dev/null)
                    [ "${'$'}CUR" = "1" ] && NEED_UNFREEZE=1
                fi
                if [ "${'$'}NEED_UNFREEZE" = "0" ] && [ -f "${'$'}EVENTS_FILE" ]; then
                    if grep -q '^frozen 1${'$'}' "${'$'}EVENTS_FILE" 2>/dev/null; then
                        NEED_UNFREEZE=1
                    fi
                fi
                if [ "${'$'}NEED_UNFREEZE" = "1" ] && [ -f "${'$'}FREEZE_FILE" ]; then
                    echo 0 > "${'$'}FREEZE_FILE" 2>/dev/null
                    return 0
                fi
                return 1
            }

            while true; do
                if [ "${'$'}GUARD_A11Y" = "1" ]; then
                    SERVICES=$(settings get secure enabled_accessibility_services)
                    if [ -z "${'$'}SERVICES" ] || [ "${'$'}SERVICES" = "null" ]; then
                        settings put secure enabled_accessibility_services "$serviceComponent"
                        settings put secure accessibility_enabled 1
                    else
                        case ":${'$'}SERVICES:" in
                            *":$serviceComponent:"*|*":$shortComponent:"*)
                                ;;
                            *)
                                settings put secure enabled_accessibility_services "${'$'}SERVICES:$serviceComponent"
                                settings put secure accessibility_enabled 1
                                ;;
                        esac
                    fi
                fi

                APP_PID=$(pidof $packageName)
                if [ -z "${'$'}APP_PID" ]; then
                    cmd package set-stopped-state --user 0 $packageName false > /dev/null 2>&1
                    am start-foreground-service -n $packageName/.keepalive.KeepAliveWakeupService --es source watchdog > /dev/null 2>&1
                    am start -n $packageName/org.traccar.client.MainActivity --ez autostart true > /dev/null 2>&1
                else
                    WAS_FROZEN=0
                    for p in ${'$'}APP_PID; do
                        if [ -r "/proc/${'$'}p/cgroup" ]; then
                            while IFS=: read -r _hid _ctrl _cgpath; do
                                if [ "${'$'}_hid" = "0" ] && [ -n "${'$'}_cgpath" ] && [ "${'$'}_cgpath" != "/" ]; then
                                    PID_CG="/sys/fs/cgroup${'$'}_cgpath"
                                    UID_CG="${'$'}{PID_CG%/*}"
                                    if [ -n "${'$'}UID_CG" ] && [ "${'$'}UID_CG" != "/sys/fs/cgroup" ] && [ "${'$'}UID_CG" != "/sys/fs/cgroup/apps" ]; then
                                        if unfreeze_cgroup "${'$'}UID_CG"; then
                                            WAS_FROZEN=1
                                        fi
                                    fi
                                    if unfreeze_cgroup "${'$'}PID_CG"; then
                                        WAS_FROZEN=1
                                    fi
                                fi
                            done < "/proc/${'$'}p/cgroup"
                        fi
                        if [ "${'$'}LOCK_OOM" = "1" ]; then
                            echo -1000 > /proc/${'$'}p/oom_score_adj 2>/dev/null
                        fi
                    done
                    if [ "${'$'}WAS_FROZEN" = "1" ]; then
                        am start-foreground-service -n $packageName/.keepalive.KeepAliveWakeupService --es source unfreeze > /dev/null 2>&1
                    fi
                fi
                sleep $intervalSeconds
            done
        """.trimIndent()
    }

    /**
     * 检查磁盘上的看门狗脚本是否与当前版本和配置一致。
     */
    fun isWatchdogScriptUpToDate(
        context: Context,
        packageName: String,
        intervalSeconds: Int = 30,
        guardAccessibility: Boolean = false,
        lockOom: Boolean = false,
    ): Boolean {
        val watchdogFile = File(context.filesDir, "traccar_watchdog.sh")
        if (!watchdogFile.exists()) return false
        val expected = buildWatchdogScript(packageName, intervalSeconds, guardAccessibility, lockOom)
        return runCatching { watchdogFile.readText() == expected }.getOrDefault(false)
    }

    /**
     * 启动独立的 Root 看门狗守护脚本 (Detached nohup 运行)。
     * - 按配置守护无障碍服务（冒号精确边界匹配，避免子串误判）
     * - 自动巡检并解除 cgroup v2（含 ColorOS HANS / AOSP Freezer）内核冻结态
     * - 按配置定时补锁 OOM Score (-1000)
     * - 进程退出或被强停时先解除 STOPPED 状态再唤醒服务（参考 SystemResurrectionCoordinator）
     */
    fun startWatchdog(
        context: Context,
        packageName: String,
        intervalSeconds: Int = 30,
        guardAccessibility: Boolean = false,
        lockOom: Boolean = false,
    ): Boolean {
        stopWatchdog(packageName)

        val watchdogFile = File(context.filesDir, "traccar_watchdog.sh")
        val scriptContent = buildWatchdogScript(
            packageName = packageName,
            intervalSeconds = intervalSeconds,
            guardAccessibility = guardAccessibility,
            lockOom = lockOom,
        )

        try {
            watchdogFile.writeText(scriptContent)
            watchdogFile.setExecutable(true, false)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to write watchdog script: ${e.message}")
            return false
        }

        val launchCmd = "nohup sh ${watchdogFile.absolutePath} > /dev/null 2>&1 &"
        val result = run(launchCmd)
        Log.i(TAG, "startWatchdog launched: ${result.success}, guardA11y=$guardAccessibility, lockOom=$lockOom")
        return isWatchdogRunning(packageName)
    }

    /**
     * 检查看门狗进程是否在运行
     */
    fun isWatchdogRunning(packageName: String): Boolean {
        val result = run("ps -ef | grep traccar_watchdog.sh | grep -v grep")
        return result.success && result.output.isNotBlank()
    }

    /**
     * 停止看门狗守护
     */
    fun stopWatchdog(packageName: String): Boolean {
        val result = run("pkill -f traccar_watchdog.sh")
        Log.i(TAG, "stopWatchdog executed: ${result.success}")
        return true
    }

    /**
     * 生成幂等且精确的无障碍服务启停命令（移植自 PermissionBridge.accessibilityCommands）。
     * 通过按冒号切分逐项比对，保留其他已启用的无障碍服务。
     */
    fun buildAccessibilityCommands(
        currentServices: String?,
        component: String,
        shortComponent: String? = null,
        enable: Boolean = true,
    ): List<String> {
        val aliases = setOfNotNull(component, shortComponent)
        val existing = currentServices
            ?.takeIf { it.isNotBlank() && it != "null" }
            ?.split(":")
            ?.filter { it.isNotBlank() }
            .orEmpty()
        val alreadyPresent = existing.any { entry -> aliases.any { it.equals(entry, ignoreCase = true) } }
        val next = if (enable) {
            if (alreadyPresent) return emptyList()
            existing + component
        } else {
            if (!alreadyPresent) return emptyList()
            existing.filterNot { entry -> aliases.any { it.equals(entry, ignoreCase = true) } }
        }
        return buildList {
            if (next.isEmpty()) {
                add("settings delete secure enabled_accessibility_services")
            } else {
                add("settings put secure enabled_accessibility_services '${next.joinToString(":")}'")
            }
            if (enable) add("settings put secure accessibility_enabled 1")
        }
    }

    /**
     * 通过 Root 权限静默激活无障碍服务 (免手动跳转，保留其他已启用服务)
     */
    fun enableAccessibilityServiceViaRoot(
        context: Context,
        packageName: String,
        serviceClass: String,
    ): Boolean {
        val serviceComponent = "$packageName/$serviceClass"
        val shortComponent = if (serviceClass.startsWith(packageName)) {
            "$packageName/${serviceClass.removePrefix(packageName)}"
        } else {
            null
        }
        val currentServices = runCatching {
            Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            )
        }.getOrNull() ?: run("settings get secure enabled_accessibility_services").output.trim()

        val commands = buildAccessibilityCommands(
            currentServices = currentServices,
            component = serviceComponent,
            shortComponent = shortComponent,
            enable = true,
        )
        if (commands.isEmpty()) {
            val enabledFlag = runCatching {
                Settings.Secure.getInt(context.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0)
            }.getOrDefault(0)
            if (enabledFlag == 1) {
                Log.i(TAG, "enableAccessibilityViaRoot: already enabled, skipping su round trip")
                return true
            }
            return run("settings put secure accessibility_enabled 1").success
        }
        val ok = runCommands(commands)
        Log.i(TAG, "enableAccessibilityViaRoot result=$ok")
        return ok
    }

    /**
     * 通过 Root 检索 LSPosed 系统数据库，检测本模块是否在框架中被勾选启用
     */
    fun isLSPosedModuleEnabledInSystem(packageName: String): Boolean {
        return try {
            val cmd = "strings /data/adb/lspd/config/modules_config.db* 2>/dev/null | grep -i $packageName"
            val res = run(cmd, timeoutSec = 3)
            res.success && res.output.contains(packageName)
        } catch (t: Throwable) {
            Log.w(TAG, "isLSPosedModuleEnabledInSystem failed: ${t.message}")
            false
        }
    }

    /**
     * 后台守护线程持续排空进程输出流，防止大量输出导致 waitFor 死锁（移植自 PermissionBridge.OutputDrain）。
     */
    private class OutputDrain(process: java.lang.Process) {
        private val collected = StringBuilder()
        private val thread = Thread {
            runCatching {
                process.inputStream.bufferedReader().use { reader ->
                    val buffer = CharArray(1024)
                    while (true) {
                        val read = reader.read(buffer)
                        if (read < 0) break
                        synchronized(collected) { collected.append(buffer, 0, read) }
                    }
                }
            }
        }.apply {
            isDaemon = true
            start()
        }

        fun await(joinMillis: Long = DRAIN_JOIN_MILLIS): String {
            runCatching { thread.join(joinMillis) }
            return synchronized(collected) { collected.toString().trim() }
        }
    }
}
