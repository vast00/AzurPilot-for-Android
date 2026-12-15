package com.azurpilot.ghio.core.manage

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import com.azurpilot.ghio.MainActivity
import com.azurpilot.ghio.R
import com.azurpilot.ghio.core.Core
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.koin.android.ext.android.inject
import timber.log.Timber

/**
 * Runtime 的前台存活边界，不执行 AP 任务或设备业务。主屏模式下通知栏按调度状态提供开始/停止调度的按钮，
 * 方便在游戏里拉下通知栏直接操作。
 *
 * Foreground lifetime boundary without AP task or device business logic. In primary mode the
 * notification offers start/stop scheduler actions following the run state, so the user can act
 * from the shade while in the game.
 */
class HostService : Service() {
    private val core: Core by inject()
    private val scope: CoroutineScope by inject()
    private var wakeLock: PowerManager.WakeLock? = null
    private var notificationUpdates: Job? = null

    /**
     * 通知里刚点了开始/停止、调度器还没真正启停的那段时间；期间收起按钮并显示「正在…」，
     * 像旧版一样一点就有变化，也防止重复点。启停完成或超时后清掉。
     *
     * The window between tapping start/stop in the notification and the scheduler actually
     * starting/stopping; the button is hidden and an in-progress text shown meanwhile, so the tap
     * shows at once like the old version and cannot be repeated. Cleared when done or timed out.
     */
    private val pending = MutableStateFlow<RunnerRequest?>(null)

    /** 通知里上一次启停失败的原因，下一次操作或超时后清掉。 / Why the last notification start/stop failed; cleared on the next action or a timeout. */
    private val failure = MutableStateFlow<String?>(null)

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "AzurPilot 运行环境", NotificationManager.IMPORTANCE_LOW))
        startForeground(NOTIFICATION_ID, buildNotification(RunnerActions.from(core.view.value), null, null))
        wakeLock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:runtime").apply { acquire() }
        active.value = true
        // 调度或设备状态变化时刷新通知；只在按钮或文字变化时重发，避免日志刷屏时反复通知。
        // Refresh on run/device state changes; re-post only when the actions or text change.
        notificationUpdates = scope.launch {
            combine(core.view.map { RunnerActions.from(it) }.distinctUntilChanged(), pending, failure) { actions, request, error ->
                Triple(actions, request, error)
            }.distinctUntilChanged().collect { (actions, request, error) ->
                // 调度器已经到了目标状态：清掉「正在…」，下一轮按实际状态显示按钮。
                // The scheduler reached the requested state: drop the in-progress state; the next round shows the real buttons.
                if (request != null && request.starting == actions.running && !actions.busy) {
                    pending.compareAndSet(request, null)
                    return@collect
                }
                runCatching {
                    getSystemService(NotificationManager::class.java)
                        .notify(NOTIFICATION_ID, buildNotification(actions, request, error))
                }.onFailure { Timber.w(it, "Could not refresh the runtime notification") }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> scope.launch {
                runCatching { core.submit("stopRuntime").await() }
                stopSelf()
            }
            // 在游戏里拉下通知栏点开始：Core 的 startRunner 会先切 16:9 并把游戏切回前台。
            // Start from the shade while in the game: Core's startRunner switches to 16:9 and brings the game forward first.
            ACTION_START_PRIMARY -> {
                val snapshot = core.view.value
                if (pending.value == null && RunnerActions.from(snapshot).canStart) {
                    request(RunnerRequest(starting = true), "startRunner", targetArgs(snapshot), "启动失败")
                }
            }
            ACTION_STOP_RUNNER -> {
                val snapshot = core.view.value
                if (pending.value == null && RunnerActions.from(snapshot).running) {
                    request(RunnerRequest(starting = false), "stopRunner", targetArgs(snapshot), "停止失败")
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        notificationUpdates?.cancel(); notificationUpdates = null
        active.value = false
        wakeLock?.release(); wakeLock = null
        super.onDestroy()
    }

    /**
     * 发出启停请求：先标记「正在…」让通知立刻变化，失败时把原因显示在通知里；
     * 超过 [PENDING_TIMEOUT_MS] 仍没到目标状态就放弃等待，失败原因也一并清掉，恢复按实际状态显示。
     *
     * Sends a start/stop request: marks it in progress first so the notification changes at
     * once, and shows the reason in the notification on failure; after [PENDING_TIMEOUT_MS]
     * without reaching the target state it stops waiting and shows the real state again.
     */
    private fun request(request: RunnerRequest, method: String, args: JsonObject, failurePrefix: String) {
        failure.value = null
        pending.value = request
        scope.launch {
            runCatching { core.submit(method, args).await() }.onFailure {
                Timber.w(it, "Notification %s failed", method)
                pending.compareAndSet(request, null)
                failure.value = "$failurePrefix：${it.message ?: it.javaClass.simpleName}"
            }
        }
        scope.launch {
            delay(PENDING_TIMEOUT_MS)
            pending.compareAndSet(request, null)
            failure.value = null
        }
    }

    private fun targetArgs(snapshot: JsonObject) = buildJsonObject {
        put("target", HostSnapshotReader.str(snapshot, "target"))
    }

    private fun buildNotification(actions: RunnerActions, request: RunnerRequest?, error: String?): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, javaClass).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        val content = when {
            request?.starting == true -> "正在启动调度器…"
            request != null -> "正在停止调度器…"
            error != null -> error
            actions.running -> "调度器运行中"
            actions.primary && actions.deviceReady -> "主屏 16:9 · 无障碍已连接"
            actions.primary -> "主屏模式：请先开启无障碍服务"
            else -> "正在管理本机运行环境"
        }
        val builder = Notification.Builder(this, CHANNEL_ID).setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("AzurPilot 运行环境守护中").setContentText(content).setOngoing(true)
            .setContentIntent(open)
            .setCategory(Notification.CATEGORY_STATUS)
            .setOnlyAlertOnce(true)
        // Android 16 起申请实时动态（置顶常驻通知）：固定在通知栏顶部并默认展开，开始/停止按钮直接可见；
        // 用户关掉了本应用的实时动态时系统不会提升，仍按普通常驻通知显示。
        // From Android 16, request a promoted ongoing (Live Update) notification: pinned to the top of the
        // shade and expanded, so the start/stop action is visible at once. When the user disabled Live
        // Updates for the app, the system does not promote it and it stays a regular ongoing notification.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA &&
            getSystemService(NotificationManager::class.java).canPostPromotedNotifications()
        ) {
            builder.extras.putBoolean(Notification.EXTRA_REQUEST_PROMOTED_ONGOING, true)
        }
        // 启停进行中或运行时正忙时不放调度按钮，和旧版一样：一点按钮就收起，防止重复点。
        // No scheduler button while a start/stop is in progress or the runtime is busy, like the old version.
        val idle = request == null && !actions.busy
        if (idle && actions.primary && actions.running) {
            val stopRunner = PendingIntent.getService(
                this, 3, Intent(this, javaClass).setAction(ACTION_STOP_RUNNER), PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(Notification.Action.Builder(null, "停止运行", stopRunner).build())
        } else if (idle && actions.primary && actions.canStart) {
            val start = PendingIntent.getService(
                this, 2, Intent(this, javaClass).setAction(ACTION_START_PRIMARY), PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(Notification.Action.Builder(null, "开始运行", start).build())
        }
        builder.addAction(Notification.Action.Builder(null, "停止运行环境", stop).build())
        return builder.build()
    }

    /**
     * 通知按钮所需的调度状态。
     *
     * The run state the notification actions depend on.
     *
     * @property primary 已选择主屏（无障碍）模式 / primary (accessibility) mode is selected
     * @property running 调度器正在运行或启动中 / the scheduler is running or starting
     * @property canStart 可以从通知启动调度器 / the scheduler can be started from the notification
     * @property deviceReady 设备已就绪（主屏模式即无障碍已连上） / the device is ready (accessibility connected in primary mode)
     * @property busy 运行时正在处理操作 / the runtime is processing an operation
     */
    private data class RunnerActions(
        val primary: Boolean,
        val running: Boolean,
        val canStart: Boolean,
        val deviceReady: Boolean,
        val busy: Boolean,
    ) {
        companion object {
            fun from(snapshot: JsonObject): RunnerActions {
                val device = HostSnapshotReader.deviceObj(snapshot)
                val primary = (HostSnapshotReader.str(device, "savedMode")
                    ?: HostSnapshotReader.str(device, "mode")) == "ACCESSIBILITY"
                val connected = HostSnapshotReader.str(snapshot, "connection") == "connected" &&
                    !HostSnapshotReader.bool(snapshot, "overviewLoading")
                val status = if (connected) HostSnapshotReader.str(HostSnapshotReader.overview(snapshot), "status") else null
                val running = status == "running" || status == "starting"
                val canStart = HostSnapshotReader.bool(snapshot, "local") && connected && status != null && !running &&
                    !HostSnapshotReader.bool(snapshot, "busy") && HostSnapshotReader.str(snapshot, "instance") != null
                return RunnerActions(
                    primary, running, canStart, HostSnapshotReader.isDeviceReady(snapshot),
                    HostSnapshotReader.bool(snapshot, "busy"),
                )
            }
        }
    }

    /** 通知里发出的启停请求；starting 为 true 表示开始。 / A start/stop request from the notification; starting is true for start. */
    private class RunnerRequest(val starting: Boolean)

    companion object {
        /** 启停请求等待调度器到位的上限。 / How long a start/stop request waits for the scheduler. */
        private const val PENDING_TIMEOUT_MS = 60_000L
        private const val CHANNEL_ID = "runtime"
        private const val NOTIFICATION_ID = 1
        private const val ACTION_STOP = "stop"
        private const val ACTION_START_PRIMARY = "com.azurpilot.ghio.action.START_PRIMARY_RUN"
        private const val ACTION_STOP_RUNNER = "com.azurpilot.ghio.action.STOP_PRIMARY_RUN"
        private val active = MutableStateFlow(false)
        val running = active.asStateFlow()
        fun start(context: Context) { context.startForegroundService(Intent(context, HostService::class.java)) }
        fun stop(context: Context) { context.stopService(Intent(context, HostService::class.java)) }
    }
}
