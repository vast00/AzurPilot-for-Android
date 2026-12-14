package com.azurpilot.ghio.coredevice.accessibility

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.SystemClock
import android.view.Display
import com.azurpilot.ghio.coredevice.privileged.RemoteServiceManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 主屏模式下，调度启动前把非 16:9 的主屏临时改成 16:9，调度结束后撤回出厂分辨率。
 *
 * 改与撤经特权进程（[RemoteServiceManager]）落到 WindowManager；只撤回自己改过的分辨率，
 * 标记持久化，App 中途被杀后下次启动也会撤回。
 *
 * In primary mode, temporarily forces a non-16:9 primary display to 16:9 before the scheduler
 * starts and reverts the factory resolution once it stops.
 *
 * Apply and revert go through the privileged process ([RemoteServiceManager]) into
 * WindowManager. Only sizes applied here are reverted; the mark is persisted so a killed app
 * still reverts on its next launch.
 */
class PrimaryResolutionSwitch(
    private val context: Context,
    private val scope: CoroutineScope,
) {
    /**
     * 调度活动的最小快照，由宿主从自身运行状态换算而来。
     *
     * Minimal scheduler-activity snapshot, derived by the host from its own run state.
     *
     * @property statusKnown 已从运行时拿到确定的调度状态 / the runtime reported a definite status
     * @property active 调度器正在运行 / the scheduler is running
     * @property busy 宿主正在执行启停等独占操作 / the host is running an exclusive start/stop operation
     * @property reachable 运行时连接可用 / the runtime connection is up
     */
    data class RunActivity(
        val statusKnown: Boolean = false,
        val active: Boolean = false,
        val busy: Boolean = false,
        val reachable: Boolean = false,
    )

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val mutex = Mutex()
    private val watching = AtomicBoolean(false)

    @Volatile
    private var appliedAt = 0L

    /**
     * 主屏不是受支持的 16:9 时改分辨率，并等待新尺寸生效。返回主屏是否已可用。
     *
     * Switches the resolution when the primary display is not a supported 16:9 size and waits
     * for it to take effect. Returns whether the display is usable.
     */
    suspend fun prepare(): Boolean = mutex.withLock {
        if (PrimaryDisplayDevice.has720p(context)) return@withLock true
        // 按物理尺寸算而不是当前尺寸：拿改过的值再算一次，连点两下会一路缩下去。
        // Fit against the physical size, not the current one, or repeated taps keep shrinking it.
        val (physicalWidth, physicalHeight) = physicalSize(context)
        val target = fit16x9(physicalWidth, physicalHeight)
        if (target == null) {
            Timber.w("primary display %dx%d cannot fit 16:9 at 720p or higher", physicalWidth, physicalHeight)
            return@withLock false
        }
        val (width, height) = target
        val applied = withContext(Dispatchers.IO) {
            runCatching { RemoteServiceManager.getInstance(SERVICE_TIMEOUT_MS).setForcedDisplaySize(width, height) }
                .onFailure { Timber.w(it, "setForcedDisplaySize failed") }
                .getOrDefault(false)
        }
        if (!applied) {
            Timber.w("primary display switch to %dx%d failed", width, height)
            return@withLock false
        }
        prefs.edit().putBoolean(KEY_APPLIED, true).apply()
        appliedAt = SystemClock.elapsedRealtime()
        Timber.i("primary display switched to %dx%d for the run", width, height)
        // WindowManager 异步下发新尺寸；运行时立刻截图会撞上旧尺寸。
        // WindowManager applies the size asynchronously; capturing at once would hit the old size.
        repeat(SETTLE_POLLS) {
            if (PrimaryDisplayDevice.has720p(context)) {
                return@withLock true
            }
            delay(SETTLE_POLL_MS)
        }
        Timber.w("primary display did not settle at 16:9")
        false
    }

    /**
     * 观察调度活动：调度器停下后撤回自己改过的分辨率。幂等。
     *
     * Watches scheduler activity and reverts a resolution applied here once the scheduler stops.
     * Idempotent.
     */
    fun watch(runState: StateFlow<RunActivity>) {
        if (!watching.compareAndSet(false, true)) return
        scope.launch(Dispatchers.IO) {
            var sawActive = false
            var unreachableSince = 0L
            // 轮询而不是 collect：状态不变时，宽限期和断联超时也要按时间推进。
            // Poll instead of collect so the grace period and disconnect timeout advance with time.
            while (isActive) {
                delay(WATCH_POLL_MS)
                val run = runState.value
                if (!prefs.getBoolean(KEY_APPLIED, false)) {
                    sawActive = false
                    unreachableSince = 0L
                    continue
                }
                val now = SystemClock.elapsedRealtime()
                val active = run.statusKnown && run.active
                if (active) sawActive = true
                unreachableSince = if (run.reachable) 0L else unreachableSince.takeIf { it > 0 } ?: now
                // 刚改完时调度器还没起来，不能当成已结束；App 重启后 appliedAt 为 0，空闲即撤回。
                // Right after applying, the scheduler is not up yet and must not count as stopped;
                // after an app restart appliedAt is 0, so idle reverts at once.
                val idle = run.statusKnown && !active && !run.busy &&
                    (sawActive || now - appliedAt > START_GRACE_MS)
                val runtimeGone = unreachableSince > 0 && now - unreachableSince > UNREACHABLE_MS &&
                    now - appliedAt > START_GRACE_MS
                if (idle || runtimeGone) {
                    revert()
                    sawActive = false
                    unreachableSince = 0L
                }
            }
        }
    }

    /**
     * 撤回本类改过的主屏分辨率；没改过时为空操作。特权进程暂不可用时保留标记，稍后再试。
     *
     * Reverts a primary-display size applied here; a no-op otherwise. Keeps the mark when the
     * privileged process is unavailable so a later attempt retries.
     */
    suspend fun revert() = mutex.withLock {
        if (!prefs.getBoolean(KEY_APPLIED, false)) return@withLock
        val cleared = withContext(Dispatchers.IO) {
            runCatching { RemoteServiceManager.getInstance(SERVICE_TIMEOUT_MS).clearForcedDisplaySize() }
                .onFailure { Timber.w(it, "clearForcedDisplaySize failed") }
                .getOrDefault(false)
        }
        if (cleared) {
            prefs.edit().remove(KEY_APPLIED).apply()
            appliedAt = 0L
            Timber.i("primary display reverted after the run")
        } else {
            Timber.w("primary display revert failed; will retry")
        }
    }

    companion object {
        private const val PREFS_NAME = "primary_resolution"
        private const val KEY_APPLIED = "applied"
        private const val SETTLE_POLLS = 30
        private const val SETTLE_POLL_MS = 100L
        private const val START_GRACE_MS = 90_000L
        private const val UNREACHABLE_MS = 30_000L
        private const val WATCH_POLL_MS = 2_000L
        private const val SERVICE_TIMEOUT_MS = 15_000L

        private const val UNIT_W = 16
        private const val UNIT_H = 9

        /** 16:9 换算的下限；再低模板无法匹配 / Lower bounds for the 16:9 fit; anything smaller breaks templates. */
        private const val MIN_LONG_SIDE = 1280
        private const val MIN_SHORT_SIDE = 720

        /**
         * 出厂物理尺寸，**不受** `setForcedDisplaySize` 影响——它是硬件 mode 的分辨率。
         * 取不到屏幕时返回 0×0，由 [fit16x9] 判成「换算无意义」。
         *
         * The factory physical size, **unaffected** by `setForcedDisplaySize` — the hardware
         * mode's resolution. Returns 0×0 when the display is unavailable, which [fit16x9] treats
         * as "fitting is meaningless".
         */
        fun physicalSize(context: Context): Pair<Int, Int> {
            val mode = context.getSystemService(DisplayManager::class.java)
                ?.getDisplay(Display.DEFAULT_DISPLAY)
                ?.mode
                ?: return 0 to 0
            return mode.physicalWidth to mode.physicalHeight
        }

        /**
         * 物理尺寸内能放下的最大 16:9，方向跟随原屏。取 16 与 9 的整倍数而不是按边裁：
         * 非整倍数的宽高在部分 ROM 上会被 SurfaceFlinger 再对齐一次，落到的实际尺寸与请求的对不上。
         * 例如 1600×2560 的平板得到 1440×2560。
         *
         * The largest 16:9 size within the physical dimensions, following the display's
         * orientation. Uses multiples of 16 and 9 instead of cropping to an edge: some ROMs
         * re-align other sizes in SurfaceFlinger, missing the request. A 1600×2560 tablet yields
         * 1440×2560.
         *
         * @return null 表示屏幕太小或读不到物理尺寸 / null when the screen is too small or unreadable
         */
        fun fit16x9(physicalWidth: Int, physicalHeight: Int): Pair<Int, Int>? {
            if (physicalWidth <= 0 || physicalHeight <= 0) return null
            val landscape = physicalWidth >= physicalHeight
            val maxLong = if (landscape) physicalWidth else physicalHeight
            val maxShort = if (landscape) physicalHeight else physicalWidth
            if (maxLong < MIN_LONG_SIDE || maxShort < MIN_SHORT_SIDE) return null
            val scale = minOf(maxLong / UNIT_W, maxShort / UNIT_H)
            val longSide = UNIT_W * scale
            val shortSide = UNIT_H * scale
            return if (landscape) longSide to shortSide else shortSide to longSide
        }
    }
}
