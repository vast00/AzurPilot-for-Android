package com.azurpilot.ghio.service

import android.content.Context
import android.os.SystemClock
import com.azurpilot.ghio.privileged.DisplaySizeGateway
import com.azurpilot.ghio.privileged.DisplaySizeResult
import com.azurpilot.ghio.privileged.PrivilegedServicePort
import com.azurpilot.ghio.proot.AzurPilotRunState
import com.azurpilot.ghio.util.ScreenSize
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import com.azurpilot.ghio.AppDispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 主屏模式下，任务启动前把非 16:9 的主屏临时改成 16:9，任务结束后撤回出厂分辨率。
 *
 * 只撤回自己改过的分辨率；标记持久化，App 中途被杀后下次启动也会撤回。
 *
 * In primary mode, temporarily forces a non-16:9 primary display to 16:9 before a task
 * starts and reverts the factory resolution when it ends.
 *
 * Only reverts sizes it applied itself; the mark is persisted so a killed app still
 * reverts on its next launch.
 */
class PrimaryResolutionSwitch(
    private val context: Context,
    private val gateway: DisplaySizeGateway,
    private val servicePort: PrivilegedServicePort,
    private val scope: CoroutineScope,
) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val mutex = Mutex()
    private val watching = AtomicBoolean(false)

    /** 上次自动改分辨率失败，需要用户手动设为 16:9。 / The last automatic switch failed; the user must set 16:9 manually. */
    @Volatile
    var applyFailed = false
        private set

    /**
     * 物理屏能放下 16:9 时，可在任务启动时自动切换，不必提前要求用户手动设置。
     *
     * Whether the physical screen fits 16:9, so the switch can happen at task start
     * instead of requiring a manual setting first.
     */
    fun canSwitch(): Boolean {
        // 失败只拦到特权进程重新连上为止，否则用户补好授权后也没法再点开始。
        if (applyFailed && servicePort.serviceOrNull() != null) applyFailed = false
        val (width, height) = ScreenSize.physical(context)
        return !applyFailed && ScreenSize.fit16x9(width, height) != null
    }

    /**
     * 主屏不是受支持的 16:9 时改分辨率，并等待新尺寸生效。返回主屏是否已可用。
     *
     * Switches the resolution when the primary display is not a supported 16:9 size and
     * waits for it to take effect. Returns whether the display is usable.
     */
    suspend fun prepare(): Boolean = mutex.withLock {
        if (PrimaryDisplayDevice.has720p(context)) return@withLock true
        when (val result = gateway.applyFit16x9()) {
            is DisplaySizeResult.Applied -> {
                prefs.edit().putBoolean(KEY_APPLIED, true).apply()
                appliedAt = SystemClock.elapsedRealtime()
                Timber.i("primary display switched to %dx%d for the run", result.width, result.height)
            }
            else -> {
                Timber.w("primary display switch failed: %s", result)
                applyFailed = true
                return@withLock false
            }
        }
        // WindowManager 异步下发新尺寸；运行时立刻截图会撞上旧尺寸。
        repeat(SETTLE_POLLS) {
            if (PrimaryDisplayDevice.has720p(context)) {
                applyFailed = false
                return@withLock true
            }
            delay(SETTLE_POLL_MS)
        }
        Timber.w("primary display did not settle at 16:9")
        applyFailed = true
        false
    }

    /**
     * 观察运行状态：调度器和工具都停下后撤回自己改过的分辨率。幂等。
     *
     * Watches the run state and reverts a resolution it applied once both the scheduler
     * and tools stop. Idempotent.
     */
    fun watch(runState: StateFlow<AzurPilotRunState>) {
        if (!watching.compareAndSet(false, true)) return
        scope.launch(AppDispatchers.IO) {
            var sawActive = false
            var unreachableSince = 0L
            // 轮询而不是 collect：状态不变时，宽限期和断联超时也要按时间推进。
            while (true) {
                delay(WATCH_POLL_MS)
                val run = runState.value
                if (!prefs.getBoolean(KEY_APPLIED, false)) {
                    sawActive = false
                    unreachableSince = 0L
                    continue
                }
                val now = SystemClock.elapsedRealtime()
                val active = run.statusKnown && (run.runnerAlive || run.toolAlive)
                if (active) sawActive = true
                unreachableSince = if (run.reachable) 0L else unreachableSince.takeIf { it > 0 } ?: now
                // 刚改完时调度器还没起来，不能当成已结束；App 重启后 appliedAt 为 0，空闲即撤回。
                val idle = run.statusKnown && !active && !run.busy &&
                    (sawActive || now - appliedAt > START_GRACE_MS)
                val runtimeGone = unreachableSince > 0 && now - unreachableSince > UNREACHABLE_MS
                if (idle || runtimeGone) {
                    revert()
                    sawActive = false
                    unreachableSince = 0L
                }
            }
        }
    }

    private suspend fun revert() = mutex.withLock {
        if (!prefs.getBoolean(KEY_APPLIED, false)) return@withLock
        when (val result = gateway.reset()) {
            DisplaySizeResult.Cleared -> {
                prefs.edit().remove(KEY_APPLIED).apply()
                Timber.i("primary display reverted after the run")
            }
            // 特权进程暂时不可用时保留标记，下次状态变化再试。
            else -> Timber.w("primary display revert failed: %s", result)
        }
    }

    private var appliedAt = 0L

    private companion object {
        const val PREFS_NAME = "primary_resolution"
        const val KEY_APPLIED = "applied"
        const val SETTLE_POLLS = 30
        const val SETTLE_POLL_MS = 100L
        const val START_GRACE_MS = 90_000L
        const val UNREACHABLE_MS = 30_000L
        const val WATCH_POLL_MS = 2_000L
    }
}
