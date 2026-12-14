package com.azurpilot.ghio.core.manage

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import timber.log.Timber

/**
 * 进程被系统杀掉后重建时恢复调度器的判定与状态记录。
 *
 * 系统内存不足时会连同运行环境杀掉 App 进程；进程重建后 [com.azurpilot.ghio.core.Core.start]
 * 会照常拉起本机运行环境，但调度器不会自己续跑。这里记录调度器最后一次确认的运行状态，并在
 * 进程启动时判断：上个进程结束时调度器在跑、且是被系统非正常结束（低内存、信号、崩溃等），
 * 才由 Core 准备运行环境（主屏切 16:9 并把游戏切回前台）后重新启动调度器。用户强行停止、
 * 从最近任务划掉、卸载更新或首次安装后不恢复。
 *
 * Decides and records scheduler restoration after the system recreates a killed process.
 *
 * Under memory pressure the system kills the app process together with its runtime; on
 * recreation [com.azurpilot.ghio.core.Core.start] starts the local runtime as usual, but the
 * scheduler does not resume by itself. This records the scheduler's last confirmed state and, on
 * process start, decides: only when the scheduler was running as the previous process ended and
 * the system ended it abnormally (low memory, a signal, a crash and so on) does Core prepare the
 * run environment (16:9 and the game in front in primary mode) and restart the scheduler. Nothing
 * is restored after a force stop, a swipe from recents, a package update or a fresh install.
 */
class RuntimeRestorer(private val context: Context) {

    private val prefs by lazy { context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }

    /**
     * 上个进程留下的调度器状态；必须在本进程开始 [recordSchedulerRunning] 之前读取。
     *
     * The scheduler state left by the previous process; read it before this process starts
     * calling [recordSchedulerRunning].
     */
    fun previousSchedulerRunning(): Boolean =
        runCatching { prefs.getBoolean(KEY_SCHEDULER_RUNNING, false) }.getOrDefault(false)

    /**
     * 把调度器是否在跑落盘：只应在状态已确认时调用，进程被杀前的最后一次确认值留给下个进程。
     *
     * Persists whether the scheduler runs. Call only with confirmed states, so the last confirmed
     * value before a kill is left for the next process.
     */
    fun recordSchedulerRunning(running: Boolean) {
        runCatching {
            if (prefs.getBoolean(KEY_SCHEDULER_RUNNING, false) != running) {
                prefs.edit().putBoolean(KEY_SCHEDULER_RUNNING, running).apply()
            }
        }.onFailure { Timber.w(it, "Could not persist the scheduler state") }
    }

    /**
     * 按上个进程的退出原因给出恢复方式。
     *
     * Returns the restore plan given the previous process's exit.
     *
     * @param wanted 本进程会自动拉起本机运行环境 / this process auto-starts the local runtime
     * @param schedulerWasRunning 上个进程结束时调度器在跑 / the scheduler ran as the previous process ended
     * @param oobeCompleted 已完成引导 / onboarding is done
     * @param remoteClientMode 正在管理远程 AP / managing a remote AP
     * @param installed 运行环境已部署 / the runtime is installed
     */
    fun plan(
        wanted: Boolean,
        schedulerWasRunning: Boolean,
        oobeCompleted: Boolean,
        remoteClientMode: Boolean,
        installed: Boolean,
    ): RestorePlan {
        val exit = lastMainProcessExit()
        val plan = restorePlan(
            wanted = wanted,
            schedulerWasRunning = schedulerWasRunning,
            oobeCompleted = oobeCompleted,
            remoteClientMode = remoteClientMode,
            installed = installed,
            exitReason = exit?.first,
            exitDescription = exit?.second,
        )
        Timber.i("Runtime restore plan=%s (exit=%s, schedulerWasRunning=%s)", plan, exit, schedulerWasRunning)
        return plan
    }

    /** 本包主进程最近一次退出的原因与描述；Android 11 以下读不到 / The main process's last exit; unavailable below Android 11. */
    private fun lastMainProcessExit(): Pair<Int, String?>? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return runCatching {
            context.getSystemService(ActivityManager::class.java)
                .getHistoricalProcessExitReasons(context.packageName, 0, EXIT_HISTORY)
                .firstOrNull { it.processName == context.packageName }
                ?.let { it.reason to it.description }
        }.onFailure { Timber.w(it, "Process exit reasons unavailable") }.getOrNull()
    }

    /**
     * 恢复方式：不恢复、只拉起会话、或拉起会话并准备运行环境后续跑调度器。
     *
     * How to restore: nothing, the session only, or the session plus the run environment and the
     * scheduler.
     */
    enum class RestorePlan { NONE, SESSION, SESSION_AND_ENVIRONMENT }

    internal companion object {
        private const val PREFS_NAME = "runtime_restore"
        private const val KEY_SCHEDULER_RUNNING = "scheduler_running"
        private const val EXIT_HISTORY = 16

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
         * 才连运行环境一起准备并续跑调度器，调度停着时不切分辨率、不把游戏切到前台。
         *
         * The restore plan: [shouldRestoreRuntime] decides on the session; the run environment is
         * prepared and the scheduler restarted only when it was running as the previous process
         * ended, so a stopped scheduler neither switches resolution nor brings the game forward.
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
