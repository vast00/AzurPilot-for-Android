package com.azurpilot.ghio.proot

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.app.Application
import android.os.Build
import com.azurpilot.ghio.AppDispatchers
import com.azurpilot.ghio.provision.RootfsProvisioner
import com.azurpilot.ghio.service.AccessibilityHelperService
import com.azurpilot.ghio.service.HostState
import com.azurpilot.ghio.settings.AppSettingsManager
import com.azurpilot.ghio.domain.RunMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

/**
 * 进程被系统杀掉后重建时恢复本机 Runtime。
 *
 * 系统内存不足时会连同 proot 会话杀掉 App 进程；无障碍服务随后把进程拉回，但会话只在界面、
 * 小组件等入口启动，调度就一直停着。这里在进程启动时检查：上个进程仍要求会话运行、且是被系统
 * 非正常结束（低内存、信号、崩溃等）时，按界面同一入口准备运行环境并拉起会话，调度器再由
 * Runtime 的「启动时记忆运行」自行续上。用户强行停止、卸载更新或首次安装后不恢复。
 *
 * Restores the local Runtime when the system recreates the app process after killing it.
 *
 * Under memory pressure the system kills the app process together with its proot session; the
 * accessibility service later brings the process back, but the session only starts from the UI,
 * widgets and similar entries, so scheduling stays stopped. On process start this checks whether
 * the previous process still wanted the session and ended abnormally (low memory, a signal, a
 * crash and so on). If so, it prepares the run environment through the same entry as the UI and
 * starts the session; the Runtime's "resume on startup" then resumes the scheduler on its own.
 * Nothing is restored after a force stop, a package update or a fresh install.
 */
class RuntimeRestorer(
    private val app: Application,
    private val scope: CoroutineScope,
    private val settings: AppSettingsManager,
    private val prootHost: ProotHost,
    private val provisioner: RootfsProvisioner,
    private val hostState: HostState,
) {

    /**
     * 在 IO 上判断并恢复，只在主进程启动时调用一次；失败只记日志。
     *
     * Decides and restores on IO; call once when the main process starts. Failures only log.
     */
    fun restoreIfNeeded() {
        scope.launch(AppDispatchers.IO) {
            runCatching { restore() }.onFailure { Timber.w(it, "Runtime restore failed") }
        }
    }

    private suspend fun restore() {
        settings.loaded.first { it }
        val exit = lastMainProcessExit()
        val decision = shouldRestoreRuntime(
            wanted = prootHost.restoreRequested,
            oobeCompleted = settings.oobeCompleted.value,
            remoteClientMode = settings.remoteClientMode.value,
            installed = provisioner.isInstalled(),
            exitReason = exit?.first,
            exitDescription = exit?.second,
        )
        if (!decision) {
            Timber.d("Runtime restore skipped (exit=%s)", exit)
            return
        }
        Timber.i("Restoring runtime after process restart (exit=%s)", exit)
        // 主屏模式先等无障碍连上，好让分辨率与游戏前台在调度续跑前就绪。
        // In primary mode wait for accessibility so resolution and the game are ready before resume.
        if (settings.runMode.value == RunMode.FOREGROUND) {
            withTimeoutOrNull(ACCESSIBILITY_WAIT_MS) { AccessibilityHelperService.isConnected.first { it } }
        }
        runCatching { hostState.ensureEnvironmentStarted() }
            .onSuccess { if (!it) Timber.w("Runtime restore: environment not ready, starting the session anyway") }
            .onFailure { Timber.w(it, "Runtime restore: environment preparation failed") }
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

    internal companion object {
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
    }
}
