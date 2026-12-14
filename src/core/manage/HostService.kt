package com.azurpilot.ghio.core.manage

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.app.LocaleManager
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.IBinder
import android.os.LocaleList
import android.os.PowerManager
import com.azurpilot.ghio.MainActivity
import com.azurpilot.ghio.R
import com.azurpilot.ghio.core.Core
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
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

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "AzurPilot 运行环境", NotificationManager.IMPORTANCE_LOW))
        startForeground(NOTIFICATION_ID, buildNotification(RunnerActions.from(core.view.value)))
        wakeLock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:runtime").apply { acquire() }
        active.value = true
        // 调度或设备状态变化时刷新通知；只在按钮或文字变化时重发，避免日志刷屏时反复通知。
        // Refresh on run/device state changes; re-post only when the actions or text change.
        notificationUpdates = scope.launch {
            core.view.map { RunnerActions.from(it) }.distinctUntilChanged().collect { actions ->
                runCatching {
                    getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(actions))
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
            ACTION_START_PRIMARY -> scope.launch {
                val snapshot = core.view.value
                if (RunnerActions.from(snapshot).canStart) {
                    runCatching { core.submit("startRunner", targetArgs(snapshot)).await() }
                        .onFailure { Timber.w(it, "Notification startRunner failed") }
                }
            }
            ACTION_STOP_RUNNER -> scope.launch {
                val snapshot = core.view.value
                if (RunnerActions.from(snapshot).running) {
                    runCatching { core.submit("stopRunner", targetArgs(snapshot)).await() }
                        .onFailure { Timber.w(it, "Notification stopRunner failed") }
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

    private fun targetArgs(snapshot: JsonObject) = buildJsonObject {
        put("target", HostSnapshotReader.str(snapshot, "target"))
    }

    /**
     * 按应用语言取文字的上下文。系统有时只把应用语言套到子进程，主进程仍按系统语言（例如英文）解析，
     * 通知就会变成英文；这里显式用应用语言建一份配置。未设应用语言时沿用当前上下文。
     *
     * A context resolving text in the app language. The system sometimes applies the per-app
     * language only to child processes and leaves the main process on the system language (e.g.
     * English), turning the notification English; build a configuration with the app language
     * explicitly. Without a per-app language the current context is kept.
     */
    private fun localized(): Context {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return this
        val app = runCatching { getSystemService(LocaleManager::class.java).applicationLocales }.getOrNull()
        if (app == null || app.isEmpty) return this
        val configuration = Configuration(resources.configuration).apply { setLocales(LocaleList(app.get(0))) }
        return createConfigurationContext(configuration)
    }

    private fun buildNotification(actions: RunnerActions): Notification {
        val text = localized()
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, javaClass).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        val content = text.getString(
            when {
                actions.running -> R.string.notification_content_running
                actions.primary && actions.deviceReady -> R.string.notification_content_primary_ready
                actions.primary -> R.string.notification_content_primary_waiting
                else -> R.string.notification_content_runtime
            },
        )
        val builder = Notification.Builder(this, CHANNEL_ID).setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(text.getString(R.string.notification_host_title)).setContentText(content).setOngoing(true)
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
        if (actions.primary && actions.running) {
            val stopRunner = PendingIntent.getService(
                this, 3, Intent(this, javaClass).setAction(ACTION_STOP_RUNNER), PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(Notification.Action.Builder(null, text.getString(R.string.notification_runner_stop), stopRunner).build())
        } else if (actions.primary && actions.canStart) {
            val start = PendingIntent.getService(
                this, 2, Intent(this, javaClass).setAction(ACTION_START_PRIMARY), PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(Notification.Action.Builder(null, text.getString(R.string.notification_runner_start), start).build())
        }
        builder.addAction(Notification.Action.Builder(null, text.getString(R.string.notification_runtime_stop), stop).build())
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
     */
    private data class RunnerActions(
        val primary: Boolean,
        val running: Boolean,
        val canStart: Boolean,
        val deviceReady: Boolean,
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
                return RunnerActions(primary, running, canStart, HostSnapshotReader.isDeviceReady(snapshot))
            }
        }
    }

    companion object {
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
