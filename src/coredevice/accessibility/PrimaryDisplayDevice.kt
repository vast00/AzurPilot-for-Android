package com.azurpilot.ghio.coredevice.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.accessibilityservice.InputMethod
import android.app.ActivityOptions
import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Point
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.view.Display
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import androidx.annotation.RequiresApi
import com.azurpilot.ghio.constant.DefaultDisplayConfig.HEIGHT
import com.azurpilot.ghio.constant.DefaultDisplayConfig.WIDTH
import com.azurpilot.ghio.domain.EquipmentCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.util.concurrent.Executors
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * 在主屏上执行无障碍截图、手势、装备码输入与目标应用生命周期操作。桥接层串行调用；
 * 系统操作在主线程，像素转换在专用线程。运行时始终使用 1280×720 坐标与帧，
 * 高于 720p 的 16:9 主屏在这里缩放。
 *
 * Executes accessibility capture, gestures, equipment-code input, and foreground app lifecycle
 * actions on the default display. The bridge serializes calls; framework operations run on main,
 * pixel conversion on a dedicated thread. The runtime always sees 1280×720 coordinates and frames;
 * 16:9 displays above 720p are scaled here.
 *
 * @param isActive 主屏模式是否已选中且就绪 / whether primary mode is selected and ready
 * @param ensureResolution 主屏不是 16:9 时尝试切换，返回是否已可用 / switches a non-16:9 display, returning usability
 */
@RequiresApi(Build.VERSION_CODES.R)
internal class PrimaryDisplayDevice(
    private val isActive: () -> Boolean,
    private val ensureResolution: suspend () -> Boolean,
) {
    private var lastCaptureAt = -CAPTURE_INTERVAL_MS
    private var restartPackage: String? = null
    private val pixels = IntArray(WIDTH * HEIGHT)
    private val frame = ByteArray(WIDTH * HEIGHT * 3)
    private val scaleTarget: Bitmap = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)
    private val scaleCanvas = Canvas(scaleTarget)
    private val scaleRect = Rect(0, 0, WIDTH, HEIGHT)
    private val scalePaint = Paint(Paint.FILTER_BITMAP_FLAG)

    /** 窗口 id 到包名的缓存，只在主线程读写。 / Window id to package cache, accessed on main only. */
    private val windowPackages = HashMap<Int, String>()

    /**
     * 返回当前主屏焦点包名，供运行时判断游戏是否在前台。
     *
     * Returns the default display's focused package for the runtime's game detection.
     */
    suspend fun currentPackage(): String = withContext(Dispatchers.Main.immediate) {
        val service = service()
        if (service.isInteractive()) service.focusedPackage() else ""
    }

    /**
     * 在主屏打开指定 Activity；若之前请求停止，则重建它的任务栈。
     *
     * Opens the activity on the default display, recreating its task after a stop request.
     */
    suspend fun startApp(target: ComponentName) = withContext(Dispatchers.Main.immediate) {
        val service = service()
        service.requireInteractive()
        val restart = restartPackage == target.packageName
        val intent = Intent(Intent.ACTION_MAIN).apply {
            component = target
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (restart) addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK)
        }
        val options = ActivityOptions.makeBasic().setLaunchDisplayId(Display.DEFAULT_DISPLAY)
        service.startActivity(intent, options.toBundle())
        if (restart) restartPackage = null
        // 记住运行时启动的游戏入口，供下次点「开始」时把它切回前台。
        service.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_GAME_COMPONENT, target.flattenToString()).apply()
    }

    /**
     * 任务开始前收起通知栏，并把后台的游戏切回主屏前台（不重启），避免首个任务误判游戏未运行而重启。
     *
     * Before a run starts, collapses the notification shade and brings the backgrounded game back to
     * the foreground without restarting it, so the first task does not mistake it for not running.
     */
    suspend fun bringGameToFront() = withContext(Dispatchers.Main.immediate) {
        val service = AccessibilityHelperService.connectedService ?: return@withContext
        if (!isActive() || !service.isInteractive()) return@withContext
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE)
        }
        val target = service.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_GAME_COMPONENT, null)?.let(ComponentName::unflattenFromString)
            ?: return@withContext
        // 通知栏收起有动画，稍等再读焦点。
        delay(FRONT_SETTLE_MS)
        if (service.readFocusedPackage() == target.packageName) return@withContext
        val intent = Intent(Intent.ACTION_MAIN).apply {
            component = target
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val options = ActivityOptions.makeBasic().setLaunchDisplayId(Display.DEFAULT_DISPLAY)
        runCatching { service.startActivity(intent, options.toBundle()) }
            .onFailure { Timber.w(it, "Could not bring the game to the foreground") }
        repeat(FRONT_WAIT_POLLS) {
            if (service.readFocusedPackage() == target.packageName) return@withContext
            delay(FRONT_SETTLE_MS)
        }
        Timber.w("Game did not take focus before the run started")
    }

    /**
     * 游戏在主屏前台时退回桌面，并要求下次启动重建任务栈。
     *
     * Goes home if the game owns the main screen and requests a fresh task on the next start.
     */
    suspend fun stopApp(packageName: String) = withContext(Dispatchers.Main.immediate) {
        val service = service()
        if (service.focusedPackage() == packageName) {
            check(service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)) {
                "Could not leave the game on the primary display"
            }
        }
        if (isActive()) restartPackage = packageName
    }

    /**
     * 截取主屏并交付 1280×720 的 BGR 帧。主屏高于 720p 时按比例缩小。在系统截图限流时短暂等待，始终交付新帧。
     *
     * Captures the default display as a 1280×720 BGR frame, downscaling 16:9 screens above 720p.
     * Briefly waits on system throttling and always returns a new frame.
     */
    suspend fun capture(packageName: String): ByteArray {
        val result = withTimeoutOrNull(CAPTURE_TIMEOUT_MS) {
            var frame: ByteArray? = null
            while (frame == null) {
                delay((lastCaptureAt + CAPTURE_INTERVAL_MS - SystemClock.uptimeMillis()).coerceAtLeast(0))
                frame = withContext(Dispatchers.Main.immediate) {
                    val service = service()
                    service.requireGame(packageName)
                    if (service.landscapeSize() == null) return@withContext null
                    lastCaptureAt = SystemClock.uptimeMillis()
                    captureOnMain(service)
                }
                // 碧蓝航线从启动页切向横屏时不能交付纵向帧，也不能拉伸。
                if (frame == null) delay(CAPTURE_INTERVAL_MS)
            }
            frame
        } ?: throw PrimaryDisplayException("capture_unavailable", "No 16:9 landscape screenshot")
        withContext(Dispatchers.Main.immediate) {
            val service = service()
            service.requireGame(packageName)
            checkNotNull(service.landscapeSize()) { "Primary display must be 16:9 in landscape" }
        }
        return result
    }

    /**
     * 在 1280×720 坐标空间中执行触摸，按主屏实际分辨率放大后派发，等待系统确认完成。
     *
     * Performs a touch given in 1280×720 space, scaled to the real landscape resolution, and waits for completion.
     */
    suspend fun gesture(packageName: String, x1: Int, y1: Int, x2: Int, y2: Int, duration: Long) {
        requireTouch(x1, y1, x2, y2, duration)
        withContext(Dispatchers.Main.immediate) {
            val service = service()
            service.requireGame(packageName)
            val scale = TouchScale(checkNotNull(service.landscapeSize()) { "Primary display must be 16:9 in landscape" })
            val path = Path().apply {
                moveTo(scale.x(x1), scale.y(y1))
                if (x1 != x2 || y1 != y2) lineTo(scale.x(x2), scale.y(y2))
            }
            val stroke = GestureDescription.StrokeDescription(path, 0L, duration)
            check(service.dispatchStroke(stroke, duration)) { "Primary display gesture did not complete" }
        }
    }

    /**
     * 拖到终点后保持按住 [holdMs] 再松手，避免列表惯性滚动；普通滑动仍走 [gesture]。
     *
     * Drags to the end point and keeps holding for [holdMs] before release so lists do not fling;
     * ordinary swipes still use [gesture].
     */
    suspend fun drag(packageName: String, x1: Int, y1: Int, x2: Int, y2: Int, duration: Long, holdMs: Long) {
        requireTouch(x1, y1, x2, y2, duration)
        require(holdMs in 0..MAX_HOLD_MS) { "Invalid hold duration" }
        withContext(Dispatchers.Main.immediate) {
            val service = service()
            service.requireGame(packageName)
            val scale = TouchScale(checkNotNull(service.landscapeSize()) { "Primary display must be 16:9 in landscape" })
            val end = scale.x(x2) to scale.y(y2)
            val move = GestureDescription.StrokeDescription(
                Path().apply {
                    moveTo(scale.x(x1), scale.y(y1))
                    lineTo(end.first, end.second)
                },
                0L, duration, holdMs > 0,
            )
            check(service.dispatchStroke(move, duration)) { "Primary display drag did not complete" }
            if (holdMs > 0) {
                // 原地延续同一笔划，手指停在终点直到松手。
                val hold = move.continueStroke(
                    Path().apply {
                        moveTo(end.first, end.second)
                        lineTo(end.first, end.second)
                    },
                    0L, holdMs, false,
                )
                check(service.dispatchStroke(hold, holdMs)) { "Primary display drag hold did not complete" }
            }
        }
    }

    private fun requireTouch(x1: Int, y1: Int, x2: Int, y2: Int, duration: Long) {
        require(x1 in 0 until WIDTH && x2 in 0 until WIDTH && y1 in 0 until HEIGHT && y2 in 0 until HEIGHT) {
            "Touch coordinates outside the 1280x720 primary display"
        }
        require(duration in 1..GestureDescription.getMaxGestureDuration()) { "Invalid gesture duration" }
    }

    /** 取像素中心再放大，避免高分辨率下触摸整体偏向左上。 / Scales pixel centers to avoid a top-left bias. */
    private class TouchScale(private val real: Point) {
        fun x(x: Int) = ((x + 0.5f) * real.x / WIDTH).coerceAtMost(real.x - 1f)
        fun y(y: Int) = ((y + 0.5f) * real.y / HEIGHT).coerceAtMost(real.y - 1f)
    }

    private suspend fun AccessibilityHelperService.dispatchStroke(
        stroke: GestureDescription.StrokeDescription,
        duration: Long,
    ): Boolean {
        val gesture = GestureDescription.Builder()
            .setDisplayId(Display.DEFAULT_DISPLAY)
            .addStroke(stroke)
            .build()
        return withTimeoutOrNull(duration + GESTURE_CALLBACK_TIMEOUT_MS) {
            suspendCancellableCoroutine { continuation ->
                val sent = dispatchGesture(gesture, object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription) = continuation.resume(true)
                    override fun onCancelled(gestureDescription: GestureDescription) = continuation.resume(false)
                }, null)
                if (!sent) continuation.resume(false)
            }
        } == true
    }

    /**
     * 把装备码写入游戏当前聚焦的输入框并提交，对应上游 ADB 的输入文本加回车。运行时先点开输入框，
     * 这里短暂等待游戏弹出可编辑的输入框；成功不表示游戏已加载装备预览。
     *
     * Writes the equipment code into the game's focused text field and submits it, matching
     * upstream's ADB text input plus Enter. The runtime taps the text box first, so this briefly waits
     * for the game's editable field; success does not imply the equipment preview has loaded.
     *
     * @param packageName 游戏包名，只向它的输入框写入 / the game package; only its field is written
     * @param code 已校验的装备码 / the validated equipment code
     */
    suspend fun inputEquipmentCode(packageName: String, code: String) {
        require(EquipmentCode.isValid(code)) { "Invalid equipment code" }
        withContext(Dispatchers.Main.immediate) {
            val service = service()
            service.requireGame(packageName)
            val field = withTimeoutOrNull(TEXT_FIELD_WAIT_MS) {
                var node = service.focusedTextField(packageName)
                while (node == null) {
                    delay(TEXT_FIELD_POLL_MS)
                    node = service.focusedTextField(packageName)
                }
                node
            } ?: throw PrimaryDisplayException("text_field_unavailable", "No focused text field in the game")
            try {
                // Unity 的输入框只在输入法提交（回车）后才读取文本；节点的 IME_ENTER 不会被当作提交，
                // 所以 Android 13+ 走无障碍输入法连接：替换文本后发送回车键与编辑器动作。
                // Unity fields read text only on an IME submit (Enter); the node's IME_ENTER is not
                // treated as one, so Android 13+ uses the accessibility input connection to replace
                // the text and send Enter plus the editor action.
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    service.submitThroughInputMethod(packageName, code)
                ) return@withContext
                setTextAndImeEnter(field, code)
            } finally {
                @Suppress("DEPRECATION")
                field.recycle()
            }
        }
    }

    /**
     * Android 13 以下的退路：直接写入节点文本并发 IME_ENTER；Unity 可能不提交，由运行时等待预览判定。
     *
     * Fallback below Android 13: writes the node text and sends IME_ENTER; Unity may not submit, and
     * the runtime's preview wait decides.
     */
    private fun setTextAndImeEnter(field: AccessibilityNodeInfo, code: String) {
        val arguments = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, code)
        }
        check(field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)) {
            "Could not enter the equipment code"
        }
        val entered = field.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        Timber.i("Equipment code via node text (IME enter accepted=%s)", entered)
    }

    /**
     * 通过无障碍输入法连接替换游戏输入框文本并提交。连接只在游戏输入框开始输入后才可用，
     * 这里短暂等待；不属于游戏的连接一律不写。返回 false 表示连接不可用，由调用方退回节点写入。
     *
     * Replaces the game's field text through the accessibility input connection and submits it. The
     * connection exists only after the game's field starts input, so this waits briefly and never
     * writes to another app's connection. Returns false when no connection is usable so the caller
     * falls back to node text.
     */
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private suspend fun AccessibilityHelperService.submitThroughInputMethod(packageName: String, code: String): Boolean {
        val method = inputMethod ?: return false.also { Timber.w("Accessibility input method unavailable") }
        val connection = withTimeoutOrNull(TEXT_FIELD_WAIT_MS) {
            var ready = gameConnection(method, packageName)
            while (ready == null) {
                delay(TEXT_FIELD_POLL_MS)
                ready = gameConnection(method, packageName)
            }
            ready
        } ?: return false.also { Timber.w("No accessibility input connection for %s", packageName) }
        connection.performContextMenuAction(android.R.id.selectAll)
        connection.commitText(code, 1, null)
        val time = SystemClock.uptimeMillis()
        connection.sendKeyEvent(KeyEvent(time, time, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 0))
        connection.sendKeyEvent(KeyEvent(time, time, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER, 0))
        delay(EDITOR_ACTION_DELAY_MS)
        // 回车后输入仍未结束时再补发编辑器动作，避免对已关闭的输入框重复提交。
        // Send the editor action only if input is still active after Enter, avoiding a double submit.
        val still = gameConnection(method, packageName)
        if (still != null) {
            val action = method.currentInputEditorInfo?.imeOptions?.and(EditorInfo.IME_MASK_ACTION)
                ?.takeIf { it != EditorInfo.IME_ACTION_NONE && it != EditorInfo.IME_ACTION_UNSPECIFIED }
                ?: EditorInfo.IME_ACTION_DONE
            still.performEditorAction(action)
        }
        Timber.i("Equipment code via accessibility input method (enter sent, editor action=%s)", still != null)
        return true
    }

    /** 游戏输入框已开始输入时返回其连接，否则 null / The game's connection once its input started, else null. */
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun gameConnection(method: InputMethod, packageName: String): InputMethod.AccessibilityInputConnection? {
        if (!method.currentInputStarted) return null
        if (method.currentInputEditorInfo?.packageName != packageName) return null
        return method.currentInputConnection
    }

    /**
     * 返回游戏中获得输入焦点的可编辑节点；不属于游戏或不可编辑时返回 null，避免写进别的 App。
     *
     * Returns the game's input-focused editable node, or null when it is not editable or belongs to
     * another app, so text never lands elsewhere.
     */
    @Suppress("DEPRECATION")
    private fun AccessibilityHelperService.focusedTextField(packageName: String): AccessibilityNodeInfo? {
        val node = findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return null
        if (node.isEditable && node.packageName?.toString() == packageName) return node
        node.recycle()
        return null
    }

    private fun service(): AccessibilityHelperService {
        check(isActive()) { "Primary display bridge stopped" }
        return checkNotNull(AccessibilityHelperService.connectedService) { "Accessibility service disconnected" }
    }

    private fun AccessibilityHelperService.isInteractive(): Boolean =
        getSystemService(PowerManager::class.java).isInteractive &&
            !getSystemService(KeyguardManager::class.java).isKeyguardLocked

    private fun AccessibilityHelperService.requireInteractive() =
        check(isInteractive()) { "Keep the primary display on and unlocked" }

    private suspend fun AccessibilityHelperService.requireGame(packageName: String) {
        // App 中途重启后运行时会接着跑，此时分辨率可能已被撤回，先尝试切回 16:9 再判定。
        if (!has720p(this)) ensureResolution()
        check(has720p(this)) { "Primary display must be 16:9 at 720p or higher" }
        requireInteractive()
        if (focusedPackage() != packageName) {
            throw PrimaryDisplayException("game_not_foreground", "Game is not in the foreground: $packageName")
        }
    }

    /**
     * 返回主屏焦点窗口的包名；暂时读不到时短暂重试，仍读不到返回空串。
     *
     * Returns the focused window's package on the default display, briefly retrying while it is
     * temporarily unreadable, or an empty string.
     */
    private suspend fun AccessibilityHelperService.focusedPackage(): String {
        repeat(FOCUS_RETRIES) {
            readFocusedPackage()?.let { return it }
            delay(FOCUS_RETRY_MS)
        }
        Timber.w("Focused window package unavailable after %d attempts", FOCUS_RETRIES)
        return ""
    }

    /**
     * 读取一次焦点窗口包名；没有焦点窗口或根节点暂不可读时返回 null。
     *
     * Reads the focused window's package once; returns null when no window is focused or its
     * root is temporarily unreadable.
     */
    @Suppress("DEPRECATION")
    private fun AccessibilityHelperService.readFocusedPackage(): String? {
        // windows 只查询默认显示器，不能从当前聚焦的虚拟屏取包名。
        val windows = windows
        try {
            // 切换 Activity 的间隙可能没有焦点窗口，不能当成游戏已退出。
            val focused = windows.firstOrNull { it.isFocused } ?: return null
            // 游戏主线程忙于加载时取根节点会超时返回 null，此时沿用该窗口之前读到的包名。
            val root = focused.root ?: return windowPackages[focused.id].also {
                Timber.w("Focused window %d root unavailable; cached=%s", focused.id, it)
            }
            try {
                val packageName = root.packageName?.toString().orEmpty()
                if (packageName.isNotEmpty()) {
                    if (windowPackages.size >= WINDOW_CACHE_SIZE) windowPackages.clear()
                    windowPackages[focused.id] = packageName
                }
                return packageName
            } finally {
                root.recycle()
            }
        } finally {
            windows.forEach { it.recycle() }
        }
    }

    /** 主屏为受支持的横屏尺寸时返回它，否则返回 null。 / Returns the landscape size when supported, else null. */
    private fun AccessibilityHelperService.landscapeSize(): Point? =
        size(this)?.takeIf { it.x > it.y && isSupported(it) }

    private suspend fun captureOnMain(service: AccessibilityHelperService): ByteArray? =
        suspendCancellableCoroutine { continuation ->
            val callback = object : AccessibilityService.TakeScreenshotCallback {
                override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                    screenshot.hardwareBuffer.use { buffer ->
                        if (!continuation.isActive) return
                        // 截图与逻辑尺寸不一致说明正在旋转，丢弃这一帧。
                        if (buffer.width <= buffer.height || !isSupported(Point(buffer.width, buffer.height))) {
                            continuation.resume(null)
                            return
                        }
                        try {
                            val bitmap = checkNotNull(Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace))
                            try {
                                val copy = checkNotNull(bitmap.copy(Bitmap.Config.ARGB_8888, false))
                                try {
                                    if (copy.width == WIDTH && copy.height == HEIGHT) {
                                        copy.getPixels(pixels, 0, WIDTH, 0, 0, WIDTH, HEIGHT)
                                    } else {
                                        // 上游模板按 1280×720 制作；缩小到复用的位图，避免每帧再分配一张。
                                        scaleCanvas.drawBitmap(copy, null, scaleRect, scalePaint)
                                        scaleTarget.getPixels(pixels, 0, WIDTH, 0, 0, WIDTH, HEIGHT)
                                    }
                                } finally {
                                    copy.recycle()
                                }
                            } finally {
                                bitmap.recycle()
                            }
                            // 桥接层逐个请求串行处理并在下一帧前写完，复用同一块缓冲以免每帧产生 2.7MB 垃圾。
                            val bgr = frame
                            var offset = 0
                            for (pixel in pixels) {
                                bgr[offset++] = pixel.toByte()
                                bgr[offset++] = (pixel ushr 8).toByte()
                                bgr[offset++] = (pixel ushr 16).toByte()
                            }
                            continuation.resume(bgr)
                        } catch (error: Exception) {
                            continuation.resumeWithException(error)
                        }
                    }
                }

                override fun onFailure(errorCode: Int) {
                    if (errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
                        continuation.resume(null)
                    } else {
                        continuation.resumeWithException(
                            PrimaryDisplayException("capture_failed", "Accessibility screenshot failed ($errorCode)")
                        )
                    }
                }
            }
            service.takeScreenshot(Display.DEFAULT_DISPLAY, screenshotExecutor, callback)
        }

    companion object {
        /**
         * 读取含旋转及系统尺寸覆盖的主屏像素范围，而非 Activity 窗口的大小。
         *
         * Reads the full logical display size with rotation and system overrides, not app bounds.
         */
        @Suppress("DEPRECATION")
        fun size(context: Context): Point? =
            context.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)
                ?.let { display -> Point().also(display::getRealSize) }

        /**
         * 校验主屏的逻辑尺寸为 16:9 且不低于 720p，允许游戏启动前的竖屏。
         *
         * Validates a 16:9 logical display size of at least 720p, allowing portrait before the game starts.
         */
        fun has720p(context: Context): Boolean = size(context)?.let(::isSupported) == true

        /**
         * 判断尺寸是否为严格 16:9 且短边不低于 720。其他比例缩放后会变形，模板无法匹配。
         *
         * Returns whether the size is exactly 16:9 with a short side of at least 720.
         * Other ratios would distort when scaled and break template matching.
         */
        fun isSupported(size: Point): Boolean {
            val long = maxOf(size.x, size.y)
            val short = minOf(size.x, size.y)
            return short >= HEIGHT && long * HEIGHT == short * WIDTH
        }

        private val screenshotExecutor = Executors.newSingleThreadExecutor { task ->
            Thread(task, "azurpilot-primary-capture").apply { isDaemon = true }
        }

        /** Android 对同一无障碍服务的连续截图限流。 / Android throttles successive screenshots per service. */
        private val CAPTURE_INTERVAL_MS = if (Build.VERSION.SDK_INT == Build.VERSION_CODES.R) 1_050L else 350L
        private const val CAPTURE_TIMEOUT_MS = 5_000L
        private const val GESTURE_CALLBACK_TIMEOUT_MS = 2_000L
        private const val PREFS_NAME = "primary_display"
        private const val KEY_GAME_COMPONENT = "game_component"
        private const val FRONT_SETTLE_MS = 300L
        private const val FRONT_WAIT_POLLS = 10
        private const val FOCUS_RETRIES = 10
        private const val FOCUS_RETRY_MS = 200L
        private const val WINDOW_CACHE_SIZE = 32
        private const val MAX_HOLD_MS = 5_000L
        private const val TEXT_FIELD_WAIT_MS = 2_000L
        private const val TEXT_FIELD_POLL_MS = 100L
        private const val EDITOR_ACTION_DELAY_MS = 300L
    }
}
