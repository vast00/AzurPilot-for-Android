package com.azurpilot.ghio.proot

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.app.Application
import android.content.Context
import android.os.Build
import com.azurpilot.ghio.AppDispatchers
import com.azurpilot.ghio.provision.RootfsProvisioner
import com.azurpilot.ghio.service.AccessibilityHelperService
import com.azurpilot.ghio.service.HostState
import com.azurpilot.ghio.settings.AppSettingsManager
import com.azurpilot.ghio.domain.RunMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

/**
 * 进程被系统杀掉后重建时恢复本机 Runtime。
 *
 * 系统内存不足时会连同 proot 会话杀掉 App 进程；无障碍服务随后把进程拉回，但会话只在界面、
 * 小组件等入口启动，调度就一直停着。这里在进程启动时检查：上个进程仍要求会话运行、且是被系统
 * 非正常结束（低内存、信号、崩溃等）时拉起会话，调度器再由 Runtime 的「启动时记忆运行」自行续上。
 * 只有上个进程结束时调度器确实在跑，才按界面同一入口准备运行环境（主屏切 16:9 并把游戏切回前台、
 * 后台模式重建虚拟屏），以免调度本就停着时把游戏弹到用户面前。用户强行停止、卸载更新或首次
 * 安装后不恢复。
 *
 * Restores the local Runtime when the system recreates the app process after killing it.
 *
 * Under memory pressure the system kills the app process together with its proot session; the
 * accessibility service later brings the process back, but the session only starts from the UI,
 * widgets and similar entries, so scheduling stays stopped. On process start this checks whether
 * the previous process still wanted the session and ended abnormally (low memory, a signal, a
 * crash and so on). If so, it starts the session; the Runtime's "resume on startup" then resumes
 * the scheduler on its own. Only when the scheduler was actually running as the process ended does
 * it prepare the run environment through the same entry as the UI (16:9 and the game in front in
 * primary mode, the virtual display in background mode), so a stopped scheduler never pops the game
 * up in front of the user. Nothing is restored after a force stop, a package update or a fresh
 * install.
 */
class RuntimeRestorer(
    private val app: Application,
    private val scope: CoroutineScope,
    private val settings: AppSettingsManager,
    private val prootHost: ProotHost,
    private val provisioner: RootfsProvisioner,
    private val hostState: HostState,
    private val runController: AzurPilotRunController,
) {

    private val prefs by lazy { app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }

    /**
     * 在 IO 上判断并恢复，只在主进程启动时调用一次；失败只记日志。
     *
     * Decides and restores on IO; call once when the main process starts. Failures only log.
     */
    fun restoreIfNeeded() {
        scope.launch(AppDispatchers.IO) {
            // 先读上个进程留下的调度状态，再开始记录本进程的，顺序不能反。
            val schedulerWasRunning = prefs.getBoolean(KEY_SCHEDULER_RUNNING, false)
            recordSchedulerState()
            runCatching { restore(schedulerWasRunning) }.onFailure { Timber.w(it, "Runtime restore failed") }
        }
    }

    /**
     * 把调度器是否在跑落盘：只在状态已确认时写，进程被杀前的最后一次确认值留给下个进程。
     *
     * Persists whether the scheduler runs, writing only confirmed states, so the last confirmed
     * value before a kill is left for the next process.
     */
    private fun recordSchedulerState() {
        scope.launch(AppDispatchers.IO) {
            runController.state
                .filter { it.statusKnown }
                .map { it.runnerAlive }
                .distinctUntilChanged()
                .collect { running ->
                    runCatching { prefs.edit().putBoolean(KEY_SCHEDULER_RUNNING, running).apply() }
                        .onFailure { Timber.w(it, "Could not persist the scheduler state") }
                }
        }
    }

    private suspend fun restore(schedulerWasRunning: Boolean) {
        settings.loaded.first { it }
        val exit = lastMainProcessExit()
        val plan = restorePlan(
            wanted = prootHost.restoreRequested,
            schedulerWasRunning = schedulerWasRunning,
            oobeCompleted = settings.oobeCompleted.value,
            remoteClientMode = settings.remoteClientMode.value,
            installed = provisioner.isInstalled(),
            exitReason = exit?.first,
            exitDescription = exit?.second,
        )
        if (plan == RestorePlan.NONE) {
            Timber.d("Runtime restore skipped (exit=%s)", exit)
            return
        }
        Timber.i("Restoring runtime after process restart (plan=%s, exit=%s)", plan, exit)
        if (plan == RestorePlan.SESSION_AND_ENVIRONMENT) {
            // 主屏模式先等无障碍连上，好让分辨率与游戏前台在调度续跑前就绪。
            // In primary mode wait for accessibility so resolution and the game are ready before resume.
            if (settings.runMode.value == RunMode.FOREGROUND) {
                withTimeoutOrNull(ACCESSIBILITY_WAIT_MS) { AccessibilityHelperService.isConnected.first { it } }
            }
            runCatching { hostState.ensureEnvironmentStarted() }
                .onSuccess { if (!it) Timber.w("Runtime restore: environment not ready, starting the session anyway") }
                .onFailure { Timber.w(it, "Runtime restore: environment preparation failed") }
        }
        prootHost.ensureStarted()
    }

    /** 本包主进程最近一次退出的原因与描述；Android 11 以下读不到 / The main process's last exit; unavailable below Android 11. */
    private fun lastMainProcessExit(): Pair<Int, String?>? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return runCatching {
            app.getSystemService(ActivityManager::class.java)
                .getHistoricalProcessExitReasons(app.packageName, 0, EXIT_HISTORY)
                .firstOrNull { it.processName == app.packageName }
                ?.let { it.reason to it.description }
        }.onFailure { Timber.w(it, "Process exit reasons unavailable") }.getOrNull()
    }

    /**
     * 恢复方式：不恢复、只拉起会话、或拉起会话并准备运行环境。
     *
     * How to restore: nothing, the session only, or the session plus the run environment.
     */
    internal enum class RestorePlan { NONE, SESSION, SESSION_AND_ENVIRONMENT }

    internal companion object {
        private const val PREFS_NAME = "runtime_restore"
        private const val KEY_SCHEDULER_RUNNING = "scheduler_running"
        private const val EXIT_HISTORY = 16
        private const val ACCESSIBILITY_WAIT_MS = 15_000L

        /** 视为「被系统结束」的退出原因 / Exit reasons treated as the system ending the process. */
        private val SYSTEM_KILL_REASONS = setOf(
            ApplicationExitInfo.REASON_LOW_MEMORY,
            ApplicationExitInfo.REASON_SIGNALED,
            ApplicationExitInfo.REASON_CRASH,
            ApplicationExitInfo.REASON_CRASH_NATIVE,
            ApplicationExitInfo.REASON_ANR,
            ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE,
            ApplicationExitInfo.REASON_FREEZER,
            ApplicationExitInfo.REASON_DEPENDENCY_DIED,
            ApplicationExitInfo.REASON_OTHER,
        )

        /**
         * 是否恢复 Runtime：上个进程要求会话运行、已完成引导、不是远程客户端、Runtime 已部署，
         * 且上次是被系统结束的。读不到退出原因（Android 11 以下）时只看前四项。
         * 从最近任务划掉（OTHER 的 remove task）视为用户关闭，不恢复。
         *
         * Whether to restore the Runtime: the previous process wanted the session, onboarding is
         * done, this is not a remote client, the Runtime is deployed, and the system ended the
         * last process. Without exit reasons (below Android 11) only the first four apply. A swipe
         * from recents (OTHER with "remove task") counts as the user closing the app.
         */
        fun shouldRestoreRuntime(
            wanted: Boolean,
            oobeCompleted: Boolean,
            remoteClientMode: Boolean,
            installed: Boolean,
            exitReason: Int?,
            exitDescription: String?,
        ): Boolean {
            if (!wanted || !oobeCompleted || remoteClientMode || !installed) return false
            if (exitReason == null) return true
            if (exitReason !in SYSTEM_KILL_REASONS) return false
            return !(exitReason == ApplicationExitInfo.REASON_OTHER &&
                exitDescription?.contains("remove task", ignoreCase = true) == true)
        }

        /**
         * 恢复方式：按 [shouldRestoreRuntime] 决定是否拉起会话；只有上个进程结束时调度器在跑，
         * 才连运行环境一起准备，调度停着时不切分辨率、不把游戏切到前台。
         *
         * The restore plan: [shouldRestoreRuntime] decides on the session; the run environment is
         * prepared too only when the scheduler was running as the previous process ended, so a
         * stopped scheduler neither switches resolution nor brings the game to the front.
         */
        fun restorePlan(
            wanted: Boolean,
            schedulerWasRunning: Boolean,
            oobeCompleted: Boolean,
            remoteClientMode: Boolean,
            installed: Boolean,
            exitReason: Int?,
            exitDescription: String?,
        ): RestorePlan = when {
            !shouldRestoreRuntime(wanted, oobeCompleted, remoteClientMode, installed, exitReason, exitDescription) ->
                RestorePlan.NONE
            schedulerWasRunning -> RestorePlan.SESSION_AND_ENVIRONMENT
            else -> RestorePlan.SESSION
        }
    }
}
