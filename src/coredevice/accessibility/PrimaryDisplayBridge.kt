package com.azurpilot.ghio.coredevice.accessibility

import android.content.ComponentName
import android.net.LocalServerSocket
import android.os.Build
import android.os.Process
import com.azurpilot.ghio.BuildConfig
import com.azurpilot.ghio.constant.DefaultDisplayConfig.HEIGHT
import com.azurpilot.ghio.constant.DefaultDisplayConfig.WIDTH
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import timber.log.Timber
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import kotlin.concurrent.thread

/**
 * 在 App 域内为 PRoot 提供主屏设备操作，串行处理同 UID 客户端请求。
 *
 * Provides primary-display operations (`ping`, `screencap`, `click`, `swipe`, `drag`,
 * `equipment_code_input`, `app_start`, `app_stop`, `app_current`) to PRoot over an abstract
 * Unix domain socket.
 *
 * @param primarySelected 主屏模式是否已选中且就绪 / whether primary mode is selected and ready
 * @param ensureResolution 主屏不是 16:9 时尝试切换，返回是否已可用 / switches a non-16:9 display, returning usability
 */
internal class PrimaryDisplayBridge(
    private val primarySelected: () -> Boolean,
    private val ensureResolution: suspend () -> Boolean,
) {
    @Volatile
    private var listener: LocalServerSocket? = null
    private val device by lazy { PrimaryDisplayDevice(primarySelected, ensureResolution) }

    val isRunning: Boolean get() = listener != null

    /** 任务开始前把游戏切回主屏前台。 / Brings the game back to the foreground before a run starts. */
    suspend fun bringGameToFront() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) device.bringGameToFront()
    }

    /** 幂等绑定监听器。 / Idempotently binds the primary-display abstract socket listener. */
    @Synchronized
    fun start() {
        if (listener != null) return
        val socket = try {
            LocalServerSocket(SOCKET_NAME)
        } catch (error: IOException) {
            Timber.w(error, "Could not bind the primary display bridge")
            return
        }
        listener = socket
        thread(isDaemon = true, name = "azurpilot-primary-bridge") { accept(socket) }
    }

    @Synchronized
    fun stop() {
        val current = listener ?: return
        listener = null
        runCatching { current.close() }
    }

    private fun accept(server: LocalServerSocket) {
        try {
            while (listener === server) {
                val client = server.accept()
                try {
                    client.use {
                        if (it.peerCredentials.uid == Process.myUid()) {
                            it.soTimeout = SOCKET_TIMEOUT_MS
                            val line = readLine(BufferedInputStream(it.inputStream)) ?: return@use
                            serve(line, it.outputStream)
                        }
                    }
                } catch (error: IOException) {
                    Timber.d("Primary display bridge connection closed: %s", error.message)
                }
            }
        } catch (error: IOException) {
            if (listener === server) Timber.w(error, "Primary display bridge listener closed")
        } finally {
            runCatching { server.close() }
            if (listener === server) listener = null
        }
    }

    private fun serve(line: String, output: OutputStream) {
        val response = JSONObject().put("ok", true)
        var frame: ByteArray? = null
        try {
            val request = JSONObject(line)
            val method = request.getString("method")
            if (method == "ping") {
                val primary = primarySelected()
                // 主屏装备码靠无障碍写入输入框，服务未连上时如实回报不支持。
                // Primary-display equipment codes go through accessibility; report unsupported while disconnected.
                val equipmentCode = primary && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                    AccessibilityHelperService.connectedService != null
                response.put("primary", primary)
                    .put("capabilities", JSONObject().put("equipmentCode", equipmentCode))
            } else {
                check(primarySelected()) { "Primary display mode is not selected" }
                check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) { "Primary display needs Android 11 or later" }
                runBlocking {
                    when (method) {
                        "app_current" -> response.put("package", device.currentPackage())
                        "app_start" -> {
                            val packageName = readPackage(request)
                            val activity = request.getString("activity")
                            require(COMPONENT_PATTERN.matches(activity)) { "Invalid activity name" }
                            device.startApp(ComponentName.createRelative(packageName, activity))
                        }
                        "app_stop" -> device.stopApp(readPackage(request))
                        // 运行时会同时传 `enter: true`；主屏实现总会提交，忽略该字段。
                        // The runtime also sends `enter: true`; the primary implementation always submits.
                        "equipment_code_input" -> device.inputEquipmentCode(
                            readPackage(request), request.getString("code").trim(),
                        )
                        "screencap" -> {
                            val bytes = device.capture(readPackage(request))
                            response.put("width", WIDTH).put("height", HEIGHT)
                                .put("channels", 3).put("length", bytes.size)
                            frame = bytes
                        }
                        "click" -> {
                            val x = request.getInt("x")
                            val y = request.getInt("y")
                            device.gesture(readPackage(request), x, y, x, y, 50)
                        }
                        "swipe" -> device.gesture(
                            readPackage(request),
                            request.getInt("x1"), request.getInt("y1"),
                            request.getInt("x2"), request.getInt("y2"),
                            request.getLong("duration"),
                        )
                        "drag" -> device.drag(
                            readPackage(request),
                            request.getInt("x1"), request.getInt("y1"),
                            request.getInt("x2"), request.getInt("y2"),
                            request.getLong("duration"), request.optLong("hold", 0L),
                        )
                        else -> error("Unknown primary display method: $method")
                    }
                }
            }
        } catch (error: Exception) {
            response.put("ok", false)
                .put("error", error.message ?: "Primary display request failed")
            if (error is PrimaryDisplayException) response.put("code", error.code)
        }
        output.write((response.toString() + "\n").toByteArray(Charsets.UTF_8))
        frame?.let(output::write)
    }

    private fun readPackage(request: JSONObject): String = request.getString("package").also {
        require(PACKAGE_PATTERN.matches(it)) { "Invalid package name" }
    }

    private fun readLine(input: BufferedInputStream): String? {
        val line = ByteArrayOutputStream()
        while (line.size() < MAX_REQUEST_BYTES) {
            when (val next = input.read()) {
                -1 -> return null
                '\n'.code -> return line.toString(Charsets.UTF_8.name())
                else -> line.write(next)
            }
        }
        return null
    }

    companion object {
        val SOCKET_NAME = "${BuildConfig.APPLICATION_ID}.primary.v1"
        /** 请求行上限，需放下最长装备码与 JSON 外壳。 / Request line cap, fitting the longest equipment code plus JSON. */
        private const val MAX_REQUEST_BYTES = 8192
        private const val SOCKET_TIMEOUT_MS = 3_000
        private val PACKAGE_PATTERN = Regex("[A-Za-z][\\w]*(?:\\.[A-Za-z][\\w]*)+")
        private val COMPONENT_PATTERN = Regex("\\.?[A-Za-z_$][\\w$]*(?:\\.[A-Za-z_$][\\w$]*)*")
    }
}

internal class PrimaryDisplayException(val code: String, message: String) : IllegalStateException(message)
