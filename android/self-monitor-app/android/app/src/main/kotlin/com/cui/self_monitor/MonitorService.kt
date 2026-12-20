// SPDX-License-Identifier: MIT
package com.cui.self_monitor

import android.Manifest
import android.app.Activity
import android.app.AppOpsManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.drawable.Icon
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.location.Location
import android.os.StatFs
import android.telephony.TelephonyManager
import org.json.JSONArray
import java.util.Calendar
import android.location.LocationListener
import android.location.LocationManager
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min

class MonitorService : Service() {

    companion object {
        const val ACTION_START = "com.cui.self_monitor.START"
        const val ACTION_STOP = "com.cui.self_monitor.STOP"
        const val ACTION_START_SHARE = "com.cui.self_monitor.START_SHARE"
        const val ACTION_STOP_SHARE = "com.cui.self_monitor.STOP_SHARE"
        const val ACTION_APPROVE_SHOT = "com.cui.self_monitor.APPROVE_SHOT"
        const val ACTION_DENY_SHOT = "com.cui.self_monitor.DENY_SHOT"
        const val ACTION_APPROVE_LOC = "com.cui.self_monitor.APPROVE_LOC"
        const val ACTION_DENY_LOC = "com.cui.self_monitor.DENY_LOC"
        const val ACTION_TOGGLE_PAUSE = "com.cui.self_monitor.TOGGLE_PAUSE"
        const val ACTION_REFRESH_PAUSE = "com.cui.self_monitor.REFRESH_PAUSE"
        const val ACTION_MEDIA_CHANGED = "com.cui.self_monitor.MEDIA_CHANGED"
        const val EXTRA_REQUEST_ID = "request_id"

        const val CHANNEL_SERVICE = "monitor_service"
        const val CHANNEL_ALERTS = "monitor_alerts"
        const val NOTIF_ID = 1001
        const val MAX_OUTBOX = 500
        const val LOCATION_UPLOAD_INTERVAL_MS = 180_000L

        @Volatile
        var isRunning: Boolean = false

        @Volatile
        var status: Map<String, Any?> = emptyMap()

        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        private val IMAGE_MEDIA = "image/jpeg".toMediaType()

        fun notifyPauseChanged(context: Context) {
            // Only a running foreground service can be asked to refresh; if it is not
            // running there is nothing to upload and callers already update tile/widget.
            if (!isRunning) {
                try { MonitorWidgetProvider.updateAll(context) } catch (_: Throwable) {}
                return
            }
            val intent = Intent(context, MonitorService::class.java).setAction(ACTION_REFRESH_PAUSE)
            try {
                context.startService(intent)
            } catch (_: Throwable) {
                try { context.startForegroundService(intent) } catch (_: Throwable) {}
            }
        }
    }

    private lateinit var prefs: SharedPreferences
    private var serverUrl = ""
    private var token = ""
    private var ignorePackages: Set<String> = emptySet()

    private var movingIntervalSec = 30L
    private var stationaryIntervalSec = 300L
    private var stationaryRadiusM = 50.0
    private var shareTimeoutSec = 600L

    private var monitoringStarted = false
    private var stopping = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private var ws: WebSocket? = null
    private var wsConnected = false
    private var wsRetryDelayMs = 2000L

    private var wakeLock: PowerManager.WakeLock? = null

    // location
    private var locationManager: LocationManager? = null
    private var locationListener: LocationListener? = null
    private var lastLocation: Location? = null
    private var lastUploadedLocation: Location? = null
    private var lastLocationUploadAtMs = 0L
    private var lastLocationTsSec = 0L
    private var lastLocationError: String? = null

    // heartbeat / usage
    private var lastHeartbeatTsSec = 0L
    private var lastUsageTsSec = 0L
    private var lastUsagePackage: String? = null
    private var lastUsageAppName: String? = null
    private var lastScreenshotTsSec = 0L
    private var lastError: String? = null
    private val outboxLock = Any()
    private var flushingOutbox = false
    private var deviceId: Int? = null
    private var lastHeartbeatAtMs = 0L

    // media projection / screenshot
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var shareDeadlineMs = 0L
    private var projectionTypeAdded = false
    private val pendingShotRequests = mutableSetOf<Int>()
    private val pendingLocRequests = mutableSetOf<Int>()

    // enhanced privacy / health / media state
    private var screenOffSinceMs = 0L
    private var screenReceiver: BroadcastReceiver? = null
    private var mediaReceiver: BroadcastReceiver? = null
    private var stepSensor: Sensor? = null
    private var stepSensorValue: Long? = null
    private var stepListener: SensorEventListener? = null
    private var lastSyncAtSec = 0L
    private var lastNotifPollAtMs = 0L
    private var lastDashboardAtMs = 0L
    private var lastGeofenceFetchAtMs = 0L
    private var lastGeofenceEvalMs = 0L
    private var lastScreenUsageCalcMs = 0L
    private var cachedScreenUsageMin: Int? = null

    private val heartbeatRunnable = object : Runnable {
        override fun run() {
            if (!monitoringStarted || stopping) return
            sendHeartbeat()
            mainHandler.postDelayed(this, 30_000L)
        }
    }

    private val locationTickRunnable = object : Runnable {
        override fun run() {
            if (!monitoringStarted || stopping) return
            val loc = lastLocation
            if (loc != null) evaluateLocationUpload(loc)
            mainHandler.postDelayed(this, 15_000L)
        }
    }

    private val usageTickRunnable = object : Runnable {
        override fun run() {
            if (!monitoringStarted || stopping) return
            pollUsage()
            mainHandler.postDelayed(this, 4_000L)
        }
    }

    private val reconnectRunnable = Runnable {
        if (!stopping && monitoringStarted) connectWs()
    }

    private val ownerPollRunnable = object : Runnable {
        override fun run() {
            if (!monitoringStarted || stopping) return
            val nowMs = System.currentTimeMillis()
            if (nowMs - lastNotifPollAtMs >= 45_000L) {
                lastNotifPollAtMs = nowMs
                try { pollOwnerNotifications() } catch (_: Throwable) {}
            }
            if (nowMs - lastDashboardAtMs >= 120_000L) {
                lastDashboardAtMs = nowMs
                try { refreshDashboard() } catch (_: Throwable) {}
            }
            if (nowMs - lastGeofenceFetchAtMs >= 600_000L) {
                lastGeofenceFetchAtMs = nowMs
                try { fetchGeofences() } catch (_: Throwable) {}
            }
            mainHandler.postDelayed(this, 15_000L)
        }
    }

    private val shareTimeoutRunnable = Runnable {
        if (mediaProjection != null) {
            lastError = "画面共享已超时自动关闭"
            stopScreenShare(clearError = false)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        prefs = getSharedPreferences("monitor_prefs", MODE_PRIVATE)
        createNotificationChannels()
        isRunning = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action ?: ACTION_START) {
            ACTION_STOP -> {
                stopMonitoring()
                return START_NOT_STICKY
            }
            ACTION_START_SHARE -> {
                readConfig()
                if (intent != null) handleStartShare(intent)
                return START_STICKY
            }
            ACTION_STOP_SHARE -> {
                stopScreenShare()
                return START_STICKY
            }
            ACTION_APPROVE_SHOT -> {
                approveShotRequest(intent?.getIntExtra(EXTRA_REQUEST_ID, -1) ?: -1)
                return START_STICKY
            }
            ACTION_DENY_SHOT -> {
                denyShotRequest(intent?.getIntExtra(EXTRA_REQUEST_ID, -1) ?: -1)
                return START_STICKY
            }
            ACTION_APPROVE_LOC -> {
                approveLocationRequest(intent?.getIntExtra(EXTRA_REQUEST_ID, -1) ?: -1)
                return START_STICKY
            }
            ACTION_DENY_LOC -> {
                denyLocationRequest(intent?.getIntExtra(EXTRA_REQUEST_ID, -1) ?: -1)
                return START_STICKY
            }
            ACTION_TOGGLE_PAUSE, ACTION_REFRESH_PAUSE -> {
                if (intent?.action == ACTION_TOGGLE_PAUSE) PauseState.togglePause(this)
                readConfig()
                if (!monitoringStarted) {
                    if (prefs.getBoolean("enabled", false)) {
                        startMonitoring()
                    } else {
                        stopSelf()
                        return START_NOT_STICKY
                    }
                }
                onPauseStateChanged()
                return START_STICKY
            }
            ACTION_MEDIA_CHANGED -> {
                if (monitoringStarted && !stopping) {
                    publishStatus()
                    sendHeartbeat()
                }
                return START_STICKY
            }
            ACTION_START -> {
                readConfig()
                if (!monitoringStarted) startMonitoring()
                if (prefs.getBoolean("enabled", false)) {
                    // make sure service survives process restarts triggered by START_STICKY
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        stopping = true
        cleanupEverything()
        isRunning = false
        status = status + mapOf("running" to false, "ws_connected" to false, "sharing" to false)
        super.onDestroy()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // keep running in background; START_STICKY handles process recreation
    }

    // -----------------------------------------------------------------------

    private fun readConfig() {
        serverUrl = (prefs.getString("server_url", "") ?: "").trim().trimEnd('/')
        token = (prefs.getString("token", "") ?: "").trim()
        ignorePackages = (prefs.getString("ignore_packages", "") ?: "")
            .split('\n', ',', ';')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()
    }

    private fun startMonitoring() {
        readConfig()
        if (serverUrl.isEmpty() || token.isEmpty()) {
            lastError = "未配置服务器地址或设备令牌"
            publishStatus()
            stopSelf()
            return
        }
        try {
            startForegroundCompat(includeProjection = false)
        } catch (t: Throwable) {
            lastError = "启动前台服务失败: ${t.message}"
            publishStatus()
            stopSelf()
            return
        }
        monitoringStarted = true
        stopping = false

        try {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "selfmonitor:service").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Throwable) {
        }

        registerStateReceivers()
        registerStepSensor()
        startLocationUpdates()
        connectWs()
        mainHandler.post(heartbeatRunnable)
        mainHandler.post(locationTickRunnable)
        mainHandler.post(usageTickRunnable)
        mainHandler.post(ownerPollRunnable)
        lastNotifPollAtMs = 0L
        lastDashboardAtMs = 0L
        lastGeofenceFetchAtMs = 0L
        updateServiceNotification()
        publishStatus()
        try { MonitorWidgetProvider.updateAll(this) } catch (_: Throwable) {}
    }

    private fun stopMonitoring() {
        stopping = true
        cleanupEverything()
        monitroingCleanup()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun monitroingCleanup() {
        mainHandler.removeCallbacksAndMessages(null)
        monitoringStarted = false
        wsConnected = false
    }

    private fun cleanupEverything() {
        mainHandler.removeCallbacks(heartbeatRunnable)
        mainHandler.removeCallbacks(locationTickRunnable)
        mainHandler.removeCallbacks(usageTickRunnable)
        mainHandler.removeCallbacks(reconnectRunnable)
        mainHandler.removeCallbacks(shareTimeoutRunnable)
        mainHandler.removeCallbacks(ownerPollRunnable)
        shareDeadlineMs = 0L
        failPendingShotRequests("监测服务已停止")
        failPendingLocRequests("监测服务已停止")
        unregisterStateReceivers()
        try {
            stepListener?.let { l -> (getSystemService(SENSOR_SERVICE) as? SensorManager)?.unregisterListener(l) }
        } catch (_: Throwable) {
        }
        stepListener = null
        stepSensor = null

        try {
            locationListener?.let { l ->
                locationManager?.removeUpdates(l)
            }
        } catch (_: Throwable) {
        }
        locationListener = null
        locationManager = null

        try {
            ws?.close(1000, "service stopped")
        } catch (_: Throwable) {
        }
        ws = null
        wsConnected = false

        val proj = mediaProjection
        releaseProjectionInternal()
        try {
            proj?.stop()
        } catch (_: Throwable) {
        }

        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Throwable) {
        }
        wakeLock = null
    }

    // -----------------------------------------------------------------------
    // WebSocket
    // -----------------------------------------------------------------------

    private fun connectWs() {
        if (stopping || !monitoringStarted) return
        if (ws != null) return
        if (serverUrl.isEmpty() || token.isEmpty()) {
            lastError = "未配置服务器地址或设备令牌"
            publishStatus()
            return
        }
        val scheme = if (serverUrl.startsWith("https://")) "wss://" else "ws://"
        val rest = serverUrl.removePrefix("https://").removePrefix("http://")
        val url = scheme + rest + "/api/v1/device/ws"
        val request = try {
            Request.Builder().url(url).header("X-Device-Token", token).build()
        } catch (t: Throwable) {
            lastError = "服务器地址无效: ${t.message}"
            publishStatus()
            return
        }
        ws = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                mainHandler.post {
                    wsConnected = true
                    wsRetryDelayMs = 2000L
                    lastError = null
                    prefs.edit().putBoolean("last_ws_connected", true).apply()
                    updateServiceNotification()
                    publishStatus()
                    maybeFlushOutbox()
                    if (!PauseState.isPaused(this@MonitorService)) {
                        Thread {
                            try { ShareUploader.flush(this@MonitorService) } catch (_: Throwable) {}
                        }.start()
                    }
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                mainHandler.post { handleWsMessage(text) }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                mainHandler.post { onWsDisconnected("连接已关闭 $code") }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                mainHandler.post { onWsDisconnected("WS连接失败: ${t.message}") }
            }
        })
    }

    private fun onWsDisconnected(msg: String) {
        wsConnected = false
        ws = null
        prefs.edit().putBoolean("last_ws_connected", false).apply()
        updateServiceNotification()
        if (!stopping && monitoringStarted) {
            lastError = msg
            publishStatus()
            mainHandler.removeCallbacks(reconnectRunnable)
            mainHandler.postDelayed(reconnectRunnable, wsRetryDelayMs)
            wsRetryDelayMs = min(wsRetryDelayMs * 2, 15_000L)
        }
    }

    private fun handleWsMessage(text: String) {
        try {
            val obj = JSONObject(text)
            when (obj.optString("type")) {
                "hello" -> {
                    deviceId = obj.optInt("device_id", deviceId ?: 0)
                    publishStatus()
                }
                "notify" -> {
                    val id = obj.optLong("id")
                    val title = obj.optString("title", "通知")
                    val body = obj.optString("body", "")
                    showAlertNotification(title, body)
                    val ack = JSONObject()
                        .put("type", "ack")
                        .put("ref_type", "notify")
                        .put("id", id)
                        .put("ts", nowSec())
                    ws?.send(ack.toString())
                }
                "screenshot_request" -> {
                    handleScreenshotRequest(obj.optInt("id"))
                }
                "location_request" -> {
                    handleLocationRequest(obj.optInt("id"))
                }
                "owner_notification" -> {
                    val n = obj.optJSONObject("notification")
                    if (n != null) handleOwnerNotification(n)
                }
                "ping" -> {
                    ws?.send("{\"type\":\"pong\"}")
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun sendWsResult(id: Int, ok: Boolean, error: String? = null, kind: String? = null, data: JSONObject? = null) {
        val obj = JSONObject().put("type", "command_result").put("id", id).put("ok", ok)
        if (kind != null) obj.put("kind", kind)
        if (data != null) obj.put("data", data)
        if (!ok) obj.put("error", error ?: "failed")
        ws?.send(obj.toString())
    }

    // -----------------------------------------------------------------------
    // HTTP
    // -----------------------------------------------------------------------

    private fun postJson(
        path: String,
        body: JSONObject,
        onOk: ((JSONObject?) -> Unit)? = null,
        onFail: (() -> Unit)? = null,
    ) {
        if (serverUrl.isEmpty() || token.isEmpty()) return
        val request = try {
            Request.Builder()
                .url(serverUrl + path)
                .header("X-Device-Token", token)
                .post(body.toString().toRequestBody(JSON_MEDIA))
                .build()
        } catch (t: Throwable) {
            lastError = "请求构造失败: ${t.message}"
            publishStatus()
            return
        }
        client.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: java.io.IOException) {
                mainHandler.post {
                    lastError = "上报失败: ${e.message}"
                    onFail?.invoke()
                    publishStatus()
                }
            }

            override fun onResponse(call: Call, response: Response) {
                response.use { r ->
                    val txt = r.body?.string() ?: ""
                    val jo = try {
                        if (txt.isNotEmpty()) JSONObject(txt) else null
                    } catch (_: Throwable) {
                        null
                    }
                    mainHandler.post {
                        if (r.isSuccessful) {
                            lastError = null
                            lastSyncAtSec = nowSec().toLong()
                            onOk?.invoke(jo)
                        } else {
                            if (r.code >= 500) onFail?.invoke()
                            lastError = "HTTP ${r.code}"
                        }
                        publishStatus()
                    }
                }
            }
        })
    }

    // -----------------------------------------------------------------------
    // Offline outbox (network failure cache)
    // -----------------------------------------------------------------------

    private fun outboxFile(): File = File(filesDir, "outbox.jsonl")

    private fun readOutbox(): MutableList<JSONObject> {
        val list = ArrayList<JSONObject>()
        try {
            val f = outboxFile()
            if (f.isFile) {
                f.forEachLine { line ->
                    try {
                        val o = JSONObject(line)
                        if (o.optString("path").isNotEmpty() && o.optJSONObject("body") != null) list.add(o)
                    } catch (_: Throwable) {
                    }
                }
            }
        } catch (_: Throwable) {
        }
        if (list.size > MAX_OUTBOX) {
            return ArrayList(list.subList(list.size - MAX_OUTBOX, list.size))
        }
        return list
    }

    private fun saveOutbox(list: List<JSONObject>) {
        try {
            val f = outboxFile()
            if (list.isEmpty()) {
                if (f.exists()) f.delete()
                return
            }
            val text = list.joinToString("\n") { it.toString() } + "\n"
            val tmp = File(filesDir, "outbox.jsonl.tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(f)) {
                f.writeText(text)
                tmp.delete()
            }
        } catch (_: Throwable) {
        }
    }

    private fun outboxSize(): Int {
        return try {
            val f = outboxFile()
            if (!f.isFile) 0 else readOutbox().size
        } catch (_: Throwable) {
            0
        }
    }

    private fun enqueueOutbox(path: String, body: JSONObject) {
        synchronized(outboxLock) {
            val list = readOutbox()
            list.add(JSONObject().put("path", path).put("body", body).put("queued_at", nowSec()))
            while (list.size > MAX_OUTBOX) list.removeAt(0)
            saveOutbox(list)
        }
        publishStatus()
    }

    private fun removeFirstOutbox() {
        synchronized(outboxLock) {
            val list = readOutbox()
            if (list.isNotEmpty()) list.removeAt(0)
            saveOutbox(list)
        }
    }

    private fun sendOrQueue(path: String, body: JSONObject, onOk: ((JSONObject?) -> Unit)? = null) {
        if (serverUrl.isEmpty() || token.isEmpty()) return
        if (PauseState.isPaused(this) && path != "/api/v1/device/heartbeat") return
        if (outboxSize() > 0) {
            enqueueOutbox(path, body)
            maybeFlushOutbox()
            return
        }
        postJson(path, body, onOk, onFail = {
            enqueueOutbox(path, body)
            maybeFlushOutbox()
        })
    }

    private fun maybeFlushOutbox() {
        if (flushingOutbox) return
        if (serverUrl.isEmpty() || token.isEmpty()) return
        if (PauseState.isPaused(this)) return
        mainHandler.post {
            if (flushingOutbox) return@post
            val list = synchronized(outboxLock) { readOutbox() }
            if (list.isEmpty()) return@post
            flushingOutbox = true
            flushNextOutbox()
        }
    }

    private fun flushNextOutbox() {
        val item = synchronized(outboxLock) { readOutbox().firstOrNull() }
        if (item == null) {
            flushingOutbox = false
            publishStatus()
            return
        }
        val path = item.optString("path")
        val body = item.optJSONObject("body")
        if (path.isEmpty() || body == null) {
            removeFirstOutbox()
            flushNextOutbox()
            return
        }
        val request = try {
            Request.Builder()
                .url(serverUrl + path)
                .header("X-Device-Token", token)
                .post(body.toString().toRequestBody(JSON_MEDIA))
                .build()
        } catch (_: Throwable) {
            flushingOutbox = false
            return
        }
        client.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: java.io.IOException) {
                mainHandler.post {
                    flushingOutbox = false
                    lastError = "补传失败，待补传 ${outboxSize()} 条: ${e.message}"
                    publishStatus()
                }
            }

            override fun onResponse(call: Call, response: Response) {
                response.use { r ->
                    mainHandler.post {
                        if (r.isSuccessful) {
                            removeFirstOutbox()
                            flushNextOutbox()
                        } else {
                            flushingOutbox = false
                            lastError = "补传失败 HTTP ${r.code}，待补传 ${outboxSize()} 条"
                            publishStatus()
                        }
                    }
                }
            }
        })
    }

    private fun applyServerConfig(jo: JSONObject?) {
        lastHeartbeatTsSec = nowSec().toLong()
        lastHeartbeatAtMs = System.currentTimeMillis()
        val cfg = jo?.optJSONObject("config")
        if (cfg != null) {
            movingIntervalSec = cfg.optLong("moving_interval_sec", movingIntervalSec).coerceAtLeast(5L)
            stationaryIntervalSec = cfg.optLong("stationary_interval_sec", stationaryIntervalSec).coerceAtLeast(10L)
            stationaryRadiusM = cfg.optDouble("stationary_radius_m", stationaryRadiusM)
            shareTimeoutSec = cfg.optLong("share_timeout_sec", shareTimeoutSec).coerceAtLeast(30L)
        }
    }

    private fun sendHeartbeat() {
        val paused = PauseState.isPaused(this)
        val body = JSONObject()
            .put("battery", batteryLevel())
            .put("charging", isCharging())
            .put("network", networkType())
            .put("screen_on", isInteractive())
            .put("sharing_active", mediaProjection != null && !paused)
            .put("app_version", appVersion())
            .put("platform", "android")
            .put("paused", paused)
            .put("last_error", lastError ?: "")
            .put("ts", nowSec())

        if (!paused) {
            val idle = idleSeconds()
            body.put("idle_seconds", idle)
            val manual = (prefs.getString("manual_status", "") ?: "").trim()
            if (manual.isNotEmpty()) body.put("manual_status", manual.take(80))
            val locationOnly = PauseState.isLocationOnly(this)
            if (!locationOnly && MediaNotificationListener.isEnabled(this)) {
                val mediaTitle = (prefs.getString("media_title", "") ?: "").trim()
                val mediaArtist = (prefs.getString("media_artist", "") ?: "").trim()
                val mediaPkg = (prefs.getString("media_package", "") ?: "").trim()
                val mediaSource = (prefs.getString("media_source", "") ?: "").trim()
                val playing = prefs.getBoolean("media_playing", false)
                if (mediaTitle.isNotEmpty()) {
                    if (ignorePackages.contains(mediaPkg)) {
                        body.put("media_title", "已隐藏")
                        body.put("media_artist", "")
                        body.put("media_source", "")
                        body.put("media_playing", playing)
                    } else {
                        body.put("media_title", mediaTitle.take(200))
                        body.put("media_artist", mediaArtist.take(200))
                        body.put("media_source", mediaSource.take(80))
                        body.put("media_playing", playing)
                    }
                }
            }
            try {
                val st = storageStats()
                if (st != null) {
                    body.put("storage_total_gb", st.first)
                    body.put("storage_free_gb", st.second)
                    body.put("storage_percent", st.third)
                }
            } catch (_: Throwable) {
            }
            if (!locationOnly) {
                val usageMin = todayScreenUsageMinutes()
                if (usageMin != null) body.put("screen_usage_min", usageMin)
            }
            val sig = signalText()
            if (sig != null) body.put("signal", sig)
            val steps = todaySteps()
            if (steps != null) body.put("steps", steps)
        }

        if (paused) {
            // Heartbeats keep the console/site showing "已暂停", but never touch the outbox.
            postJson("/api/v1/device/heartbeat", body, onOk = { jo ->
                applyServerConfig(jo)
                publishStatus()
            })
            return
        }
        if (outboxSize() > 0) {
            maybeFlushOutbox()
            return
        }
        sendOrQueue("/api/v1/device/heartbeat", body) { jo ->
            applyServerConfig(jo)
            publishStatus()
        }
    }

    // -----------------------------------------------------------------------
    // Media / health / pause helpers
    // -----------------------------------------------------------------------

    private fun registerStateReceivers() {
        try {
            screenOffSinceMs = if (!isInteractive()) System.currentTimeMillis() else 0L
            val screen = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    when (intent?.action) {
                        Intent.ACTION_SCREEN_OFF -> screenOffSinceMs = System.currentTimeMillis()
                        Intent.ACTION_SCREEN_ON -> {
                            screenOffSinceMs = 0L
                            if (monitoringStarted) {
                                publishStatus()
                                updateServiceNotification()
                            }
                        }
                    }
                }
            }
            screenReceiver = screen
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
            }
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(screen, filter, RECEIVER_NOT_EXPORTED)
            else registerReceiver(screen, filter)
        } catch (_: Throwable) {
        }
        try {
            val media = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    if (intent?.action == ACTION_MEDIA_CHANGED && monitoringStarted && !stopping) {
                        publishStatus()
                    }
                }
            }
            mediaReceiver = media
            val mf = IntentFilter(ACTION_MEDIA_CHANGED)
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(media, mf, RECEIVER_NOT_EXPORTED)
            else registerReceiver(media, mf)
        } catch (_: Throwable) {
        }
    }

    private fun unregisterStateReceivers() {
        try { screenReceiver?.let { unregisterReceiver(it) } } catch (_: Throwable) {}
        screenReceiver = null
        try { mediaReceiver?.let { unregisterReceiver(it) } } catch (_: Throwable) {}
        mediaReceiver = null
    }

    private fun registerStepSensor() {
        try {
            if (Build.VERSION.SDK_INT >= 29 &&
                checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION) != PackageManager.PERMISSION_GRANTED
            ) return
            val sm = getSystemService(SENSOR_SERVICE) as? SensorManager ?: return
            val sensor = sm.getDefaultSensor(Sensor.TYPE_STEP_COUNTER) ?: return
            val listener = object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent?) {
                    val v = event?.values?.firstOrNull()?.toLong() ?: return
                    stepSensorValue = v
                }
                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
            }
            stepSensor = sensor
            stepListener = listener
            sm.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_NORMAL)
        } catch (_: Throwable) {
        }
    }

    private fun idleSeconds(): Double {
        if (isInteractive()) return 0.0
        if (screenOffSinceMs <= 0L) return 0.0
        return ((System.currentTimeMillis() - screenOffSinceMs) / 1000.0).coerceAtLeast(0.0)
    }

    private fun storageStats(): Triple<Double, Double, Double>? {
        return try {
            val st = StatFs(filesDir.path)
            val total = st.totalBytes.toDouble()
            val free = st.availableBytes.toDouble()
            if (total <= 0.0) return null
            val totalGb = total / (1024.0 * 1024.0 * 1024.0)
            val freeGb = free / (1024.0 * 1024.0 * 1024.0)
            val percent = ((total - free) * 100.0 / total)
            Triple(round1(totalGb), round1(freeGb), round1(percent))
        } catch (_: Throwable) {
            null
        }
    }

    private fun round1(v: Double): Double = kotlin.math.round(v * 10.0) / 10.0

    private fun todayScreenUsageMinutes(): Int? {
        if (!hasUsageAccess()) return null
        val nowMs = System.currentTimeMillis()
        if (cachedScreenUsageMin != null && nowMs - lastScreenUsageCalcMs < 300_000L) return cachedScreenUsageMin
        return try {
            val cal = Calendar.getInstance()
            cal.set(Calendar.HOUR_OF_DAY, 0)
            cal.set(Calendar.MINUTE, 0)
            cal.set(Calendar.SECOND, 0)
            cal.set(Calendar.MILLISECOND, 0)
            val usm = getSystemService(USAGE_STATS_SERVICE) as UsageStatsManager
            val stats = usm.queryAndAggregateUsageStats(cal.timeInMillis, nowMs)
            var total = 0L
            for (s in stats.values) total += s.totalTimeInForeground
            val mins = (total / 60_000L).toInt()
            cachedScreenUsageMin = mins
            lastScreenUsageCalcMs = nowMs
            mins
        } catch (_: Throwable) {
            null
        }
    }

    private fun signalText(): String? {
        return try {
            if (Build.VERSION.SDK_INT < 28) return null
            val tm = getSystemService(TELEPHONY_SERVICE) as? TelephonyManager ?: return null
            val ss = tm.signalStrength ?: return null
            val level = ss.level.coerceIn(0, 4)
            when (level) {
                0 -> "无信号"
                1 -> "弱"
                2 -> "中"
                3 -> "良"
                else -> "强"
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun todaySteps(): Int? {
        val raw = stepSensorValue ?: return null
        return try {
            val day = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())
            val savedDay = prefs.getString("steps_day", "") ?: ""
            var baseline = prefs.getLong("steps_baseline", -1L)
            if (savedDay != day || baseline < 0 || raw < baseline) {
                baseline = raw
                prefs.edit().putString("steps_day", day).putLong("steps_baseline", baseline).apply()
            }
            (raw - baseline).coerceAtLeast(0L).toInt()
        } catch (_: Throwable) {
            null
        }
    }

    private fun handleOwnerNotification(n: JSONObject) {
        val id = n.optLong("id", 0L)
        val seen = prefs.getLong("last_seen_notif_id", 0L)
        if (id > 0L && id > seen) {
            prefs.edit().putLong("last_seen_notif_id", id).apply()
        }
        if (id > 0L && id <= lastNotifiedId) return
        if (id > 0L) lastNotifiedId = id
        val title = n.optString("title", "新通知").ifBlank { "新通知" }
        val body = n.optString("body", "")
        showAlertNotification(title, body, route = "notifications", fixedId = (5000 + (id % 100000)).toInt())
        try { MonitorWidgetProvider.refresh(this) } catch (_: Throwable) {}
    }

    private var lastNotifiedId: Long = 0L

    private fun pollOwnerNotifications() {
        if (serverUrl.isEmpty() || token.isEmpty()) return
        Thread {
            try {
                val res = AppApi.getJson(this, "/api/v1/owner/notifications?limit=15")
                if (res.ok && res.data != null) {
                    val arr = res.data.optJSONArray("notifications") ?: return@Thread
                    val seen = prefs.getLong("last_seen_notif_id", 0L)
                    var maxId = seen
                    val fresh = ArrayList<JSONObject>()
                    for (i in arr.length() - 1 downTo 0) {
                        val o = arr.optJSONObject(i) ?: continue
                        val id = o.optLong("id", 0L)
                        if (id > seen && id > lastNotifiedId) fresh.add(o)
                        if (id > maxId) maxId = id
                    }
                    if (seen == 0L) {
                        // First run: baseline existing notifications, don't replay history.
                        prefs.edit().putLong("last_seen_notif_id", maxId).apply()
                    } else {
                        for (o in fresh) {
                            mainHandler.post { handleOwnerNotification(o) }
                        }
                        if (maxId > seen) prefs.edit().putLong("last_seen_notif_id", maxId).apply()
                    }
                    val unread = res.data.optInt("unread_count", 0)
                    if (unread >= 0) {
                        prefs.edit().putInt("last_unread_count", unread).apply()
                        mainHandler.post { MonitorWidgetProvider.updateAll(this) }
                    }
                }
            } catch (_: Throwable) {
            }
        }.start()
    }

    private fun refreshDashboard() {
        if (serverUrl.isEmpty() || token.isEmpty()) return
        Thread {
            try {
                val res = AppApi.getJson(this, "/api/v1/owner/dashboard")
                if (res.ok && res.data != null) {
                    prefs.edit().putString("last_dashboard_json", res.data.toString()).apply()
                    mainHandler.post { MonitorWidgetProvider.updateAll(this) }
                }
            } catch (_: Throwable) {
            }
        }.start()
    }

    private fun fetchGeofences() {
        if (serverUrl.isEmpty() || token.isEmpty()) return
        Thread {
            try {
                val res = AppApi.getJson(this, "/api/v1/owner/geofences")
                if (res.ok && res.data != null) {
                    val arr = res.data.optJSONArray("geofences") ?: JSONArray()
                    prefs.edit().putString("geofences_json", arr.toString()).apply()
                }
            } catch (_: Throwable) {
            }
        }.start()
    }

    private fun evaluateGeofences(loc: Location) {
        if (PauseState.isPaused(this)) return
        val nowMs = System.currentTimeMillis()
        if (nowMs - lastGeofenceEvalMs < 5_000L) return
        lastGeofenceEvalMs = nowMs
        try {
            val raw = prefs.getString("geofences_json", "") ?: ""
            if (raw.isBlank()) return
            val fences = JSONArray(raw)
            if (fences.length() == 0) return
            val inside = try { JSONObject(prefs.getString("geofence_state", "{}") ?: "{}") } catch (_: Throwable) { JSONObject() }
            var changed = false
            for (i in 0 until fences.length()) {
                val f = fences.optJSONObject(i) ?: continue
                val id = f.optInt("id", 0)
                if (id <= 0) continue
                val lat = f.optDouble("lat", Double.NaN)
                val lon = f.optDouble("lon", Double.NaN)
                val radius = f.optDouble("radius_m", 150.0)
                if (lat.isNaN() || lon.isNaN()) continue
                val dist = haversineMeters(loc.latitude, loc.longitude, lat, lon)
                val nowInside = dist <= radius
                val key = id.toString()
                val wasInside = inside.optBoolean(key, false)
                if (nowInside != wasInside) {
                    inside.put(key, nowInside)
                    changed = true
                    val event = if (nowInside) "arrive" else "leave"
                    sendOrQueue(
                        "/api/v1/device/geofence-event",
                        JSONObject()
                            .put("geofence_id", id)
                            .put("event", event)
                            .put("lat", loc.latitude)
                            .put("lon", loc.longitude)
                            .put("ts", loc.time / 1000.0),
                    )
                }
            }
            if (changed) prefs.edit().putString("geofence_state", inside.toString()).apply()
        } catch (_: Throwable) {
        }
    }

    private fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6371000.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = Math.sin(dLat / 2) * Math.sin(dLat / 2) +
            Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2)) *
            Math.sin(dLon / 2) * Math.sin(dLon / 2)
        return 2 * r * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a))
    }

    private fun onPauseStateChanged() {
        val paused = PauseState.isPaused(this)
        if (paused) {
            if (mediaProjection != null) stopScreenShare()
            failPendingShotRequests("共享已暂停")
            failPendingLocRequests("共享已暂停")
        } else {
            lastUsagePackage = null
            lastSyncAtSec = lastSyncAtSec
            maybeFlushOutbox()
            Thread {
                try { ShareUploader.flush(this) } catch (_: Throwable) {}
            }.start()
        }
        lastError = null
        updateServiceNotification()
        publishStatus()
        sendHeartbeat()
        try {
            MonitorWidgetProvider.updateAll(this)
            MonitorTileService.requestTileUpdate(this)
        } catch (_: Throwable) {
        }
    }

    // -----------------------------------------------------------------------
    // Location
    // -----------------------------------------------------------------------

    private fun hasFineLocation(): Boolean =
        checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun startLocationUpdates() {
        if (!hasFineLocation()) {
            lastLocationError = "缺少定位权限"
            lastError = "缺少定位权限"
            publishStatus()
            return
        }
        val lm = getSystemService(LOCATION_SERVICE) as LocationManager
        locationManager = lm
        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                lastLocation = location
                evaluateGeofences(location)
                evaluateLocationUpload(location)
            }

            override fun onProviderEnabled(provider: String) {}
            override fun onProviderDisabled(provider: String) {}
        }
        locationListener = listener
        try {
            if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 15_000L, 0f, listener, Looper.getMainLooper())
            }
        } catch (t: Throwable) {
            lastLocationError = "GPS不可用: ${t.message}"
        }
        try {
            if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 30_000L, 0f, listener, Looper.getMainLooper())
            }
        } catch (t: Throwable) {
            lastLocationError = "网络定位不可用: ${t.message}"
        }
        try {
            val candidates = listOfNotNull(
                lm.getLastKnownLocation(LocationManager.GPS_PROVIDER),
                lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER),
                lm.getLastKnownLocation(LocationManager.PASSIVE_PROVIDER),
            )
            val best = candidates.maxByOrNull { it.time }
            if (best != null) {
                lastLocation = best
                evaluateLocationUpload(best)
            }
        } catch (_: Throwable) {
        }
        publishStatus()
    }

    private fun evaluateLocationUpload(loc: Location) {
        val nowMs = System.currentTimeMillis()
        // 固定每 3 分钟上传一次位置，不再按移动/静止状态调整间隔。
        if (lastUploadedLocation != null && nowMs - lastLocationUploadAtMs < LOCATION_UPLOAD_INTERVAL_MS) return
        uploadLocation(loc)
    }

    private fun uploadLocation(loc: Location) {
        if (!monitoringStarted) return
        if (PauseState.isPaused(this)) return
        val body = JSONObject()
            .put("lat", loc.latitude)
            .put("lon", loc.longitude)
            .put("accuracy", loc.accuracy.toDouble())
            .put("altitude", loc.altitude)
            .put("speed", loc.speed.toDouble())
            .put("bearing", loc.bearing.toDouble())
            .put("provider", loc.provider ?: "")
            .put("battery", batteryLevel())
            .put("charging", isCharging())
            .put("ts", loc.time / 1000.0)
        lastUploadedLocation = loc
        lastLocationUploadAtMs = System.currentTimeMillis()
        lastLocationTsSec = loc.time / 1000L
        lastLocationError = null
        sendOrQueue("/api/v1/device/location", body)
        publishStatus()
    }

    // -----------------------------------------------------------------------
    // Usage stats
    // -----------------------------------------------------------------------

    private fun hasUsageAccess(): Boolean {
        return try {
            val appOps = getSystemService(APP_OPS_SERVICE) as AppOpsManager
            val mode = appOps.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                packageName,
            )
            mode == AppOpsManager.MODE_ALLOWED
        } catch (_: Throwable) {
            false
        }
    }

    private fun pollUsage() {
        if (!hasUsageAccess()) return
        if (PauseState.isPaused(this) || PauseState.isLocationOnly(this)) return
        val usm = getSystemService(USAGE_STATS_SERVICE) as UsageStatsManager
        val end = System.currentTimeMillis()
        val start = end - 15_000L
        val events = usm.queryEvents(start, end)
        val ev = UsageEvents.Event()
        var current: String? = null
        var currentTs: Long = end
        while (events.hasNextEvent()) {
            events.getNextEvent(ev)
            if (ev.eventType == UsageEvents.Event.ACTIVITY_RESUMED ||
                ev.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND
            ) {
                current = ev.packageName
                currentTs = ev.timeStamp
            }
        }
        if (current == null || current == packageName) return

        val hidden = ignorePackages.contains(current)
        val targetPkg = if (hidden) "__hidden__" else current
        val nowMs = System.currentTimeMillis()
        val changed = targetPkg != lastUsagePackage
        val periodic = nowMs - lastUsageTsSec * 1000L >= 60_000L
        if (!changed && !periodic) return

        val event = if (changed) "foreground" else "heartbeat"
        val appName = if (hidden) "已隐藏" else appLabel(current)
        lastUsagePackage = targetPkg
        lastUsageAppName = appName
        lastUsageTsSec = nowMs / 1000L
        sendOrQueue(
            "/api/v1/device/usage",
            JSONObject()
                .put("package", targetPkg)
                .put("app_name", appName)
                .put("event", event)
                .put("ts", currentTs / 1000.0),
        )
        publishStatus()
    }

    private fun appLabel(pkg: String): String {
        return try {
            val info = packageManager.getApplicationInfo(pkg, 0)
            packageManager.getApplicationLabel(info).toString()
        } catch (_: Throwable) {
            pkg
        }
    }

    // -----------------------------------------------------------------------
    // Screen sharing / screenshots
    // -----------------------------------------------------------------------

    private fun handleStartShare(intent: Intent) {
        if (PauseState.isPaused(this)) {
            lastError = "共享已暂停，无法开启画面共享"
            updateServiceNotification()
            publishStatus()
            return
        }
        val resultCode = intent.getIntExtra("result_code", Activity.RESULT_CANCELED)
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra("data", Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra("data")
        }
        if (resultCode != Activity.RESULT_OK || data == null) {
            lastError = "画面共享授权已取消"
            publishStatus()
            return
        }
        try {
            if (mediaProjection != null) stopScreenShare()
            // On Android 14 the foreground service must already have the
            // mediaProjection type before getMediaProjection() is called.
            startForegroundCompat(includeProjection = true)
            val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val projection = mpm.getMediaProjection(resultCode, data)
                ?: throw IllegalStateException("MediaProjection is null")
            mediaProjection = projection

            val metrics = resources.displayMetrics
            val width = max(1, metrics.widthPixels)
            val height = max(1, metrics.heightPixels)
            val density = metrics.densityDpi

            // Register the callback before creating the virtual display (required on Android 14+).
            projection.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    mainHandler.post {
                        if (mediaProjection != null) {
                            releaseProjectionInternal()
                            failPendingShotRequests("画面共享已关闭")
                            shareDeadlineMs = 0L
                            mainHandler.removeCallbacks(shareTimeoutRunnable)
                            updateServiceNotification()
                            publishStatus()
                        }
                    }
                }
            }, mainHandler)

            val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
            imageReader = reader
            virtualDisplay = projection.createVirtualDisplay(
                "selfmonitor",
                width,
                height,
                density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                mainHandler,
            )

            shareDeadlineMs = System.currentTimeMillis() + shareTimeoutSec * 1000L
            mainHandler.removeCallbacks(shareTimeoutRunnable)
            mainHandler.postDelayed(shareTimeoutRunnable, shareTimeoutSec * 1000L)
            lastError = null
            updateServiceNotification()
            publishStatus()
        } catch (t: Throwable) {
            lastError = "开启画面共享失败: ${t.javaClass.simpleName}: ${t.message}"
            val proj = mediaProjection
            releaseProjectionInternal()
            try {
                proj?.stop()
            } catch (_: Throwable) {
            }
            shareDeadlineMs = 0L
            updateServiceNotification()
            publishStatus()
        }
    }

    private fun stopScreenShare(clearError: Boolean = true) {
        mainHandler.removeCallbacks(shareTimeoutRunnable)
        shareDeadlineMs = 0L
        val proj = mediaProjection
        releaseProjectionInternal()
        failPendingShotRequests("画面共享已关闭")
        try {
            proj?.stop()
        } catch (_: Throwable) {
        }
        if (clearError) lastError = null
        updateServiceNotification()
        publishStatus()
    }

    private fun releaseProjectionInternal() {
        try {
            virtualDisplay?.release()
        } catch (_: Throwable) {
        }
        virtualDisplay = null
        try {
            imageReader?.close()
        } catch (_: Throwable) {
        }
        imageReader = null
        mediaProjection = null
    }

    private fun handleScreenshotRequest(requestId: Int) {
        if (requestId <= 0) return
        if (PauseState.isPaused(this)) {
            sendWsResult(requestId, false, "共享已暂停")
            return
        }
        if (mediaProjection == null || imageReader == null) {
            sendWsResult(requestId, false, "未开启画面共享")
            return
        }
        requestShotApproval(requestId)
    }

    // -----------------------------------------------------------------------
    // Remote location request (user approval required)
    // -----------------------------------------------------------------------

    private fun locNotificationId(requestId: Int): Int = 4500 + (requestId % 100000)

    private fun handleLocationRequest(requestId: Int) {
        if (requestId <= 0) return
        if (PauseState.isPaused(this)) {
            sendWsResult(requestId, false, "共享已暂停", kind = "location")
            return
        }
        requestLocationApproval(requestId)
    }

    private fun requestLocationApproval(requestId: Int) {
        if (!pendingLocRequests.add(requestId)) return
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            pendingLocRequests.remove(requestId)
            sendWsResult(requestId, false, "未授予通知权限，无法确认定位请求", kind = "location")
            return
        }
        try {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            val approveIntent = PendingIntent.getService(
                this,
                200000 + requestId * 2 + 1,
                Intent(this, MonitorService::class.java)
                    .setAction(ACTION_APPROVE_LOC)
                    .putExtra(EXTRA_REQUEST_ID, requestId),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val denyIntent = PendingIntent.getService(
                this,
                200000 + requestId * 2 + 2,
                Intent(this, MonitorService::class.java)
                    .setAction(ACTION_DENY_LOC)
                    .putExtra(EXTRA_REQUEST_ID, requestId),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val notification = Notification.Builder(this, CHANNEL_ALERTS)
                .setSmallIcon(R.drawable.ic_stat_monitor)
                .setContentTitle("定位请求")
                .setContentText("对方请求获取你的当前位置，是否同意？")
                .setStyle(Notification.BigTextStyle().bigText("同意后会发送当前定位（详细坐标仅控制台可见），拒绝则不会发送。"))
                .setAutoCancel(true)
                .setOngoing(false)
                .setCategory(Notification.CATEGORY_MESSAGE)
                .setContentIntent(openAppIntent())
                .addAction(
                    Notification.Action.Builder(
                        Icon.createWithResource(this, R.drawable.ic_stat_monitor), "同意", approveIntent,
                    ).build()
                )
                .addAction(
                    Notification.Action.Builder(
                        Icon.createWithResource(this, R.drawable.ic_stat_monitor), "拒绝", denyIntent,
                    ).build()
                )
                .build()
            nm.notify(locNotificationId(requestId), notification)
        } catch (t: Throwable) {
            pendingLocRequests.remove(requestId)
            sendWsResult(requestId, false, "弹出定位确认失败: ${t.message}", kind = "location")
        }
    }

    private fun approveLocationRequest(requestId: Int) {
        if (!pendingLocRequests.remove(requestId)) return
        cancelLocNotification(requestId)
        if (PauseState.isPaused(this)) {
            sendWsResult(requestId, false, "共享已暂停", kind = "location")
            return
        }
        var loc = lastLocation
        if (loc == null) {
            try {
                val lm = getSystemService(LOCATION_SERVICE) as LocationManager
                val cands = listOfNotNull(
                    lm.getLastKnownLocation(LocationManager.GPS_PROVIDER),
                    lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER),
                    lm.getLastKnownLocation(LocationManager.PASSIVE_PROVIDER),
                )
                loc = cands.maxByOrNull { it.time }
            } catch (_: Throwable) {
            }
        }
        if (loc == null) {
            sendWsResult(requestId, false, "暂无位置信息", kind = "location")
            return
        }
        lastLocation = loc
        val data = JSONObject()
            .put("lat", loc.latitude).put("lon", loc.longitude)
            .put("accuracy", loc.accuracy.toDouble())
            .put("altitude", loc.altitude)
            .put("speed", loc.speed.toDouble())
            .put("bearing", loc.bearing.toDouble())
            .put("ts", loc.time / 1000.0)
        sendWsResult(requestId, true, kind = "location", data = data)
    }

    private fun denyLocationRequest(requestId: Int) {
        if (!pendingLocRequests.remove(requestId)) return
        cancelLocNotification(requestId)
        sendWsResult(requestId, false, "对方拒绝了定位请求", kind = "location")
    }

    private fun cancelLocNotification(requestId: Int) {
        try {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(locNotificationId(requestId))
        } catch (_: Throwable) {
        }
    }

    private fun failPendingLocRequests(reason: String) {
        if (pendingLocRequests.isEmpty()) return
        val ids = pendingLocRequests.toList()
        pendingLocRequests.clear()
        for (id in ids) {
            cancelLocNotification(id)
            sendWsResult(id, false, reason, kind = "location")
        }
    }

    private fun shotNotificationId(requestId: Int): Int = 4000 + (requestId % 100000)

    private fun requestShotApproval(requestId: Int) {
        if (!pendingShotRequests.add(requestId)) return
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            pendingShotRequests.remove(requestId)
            sendWsResult(requestId, false, "未授予通知权限，无法确认截图")
            return
        }
        try {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            val approveIntent = PendingIntent.getService(
                this,
                requestId * 2 + 1,
                Intent(this, MonitorService::class.java)
                    .setAction(ACTION_APPROVE_SHOT)
                    .putExtra(EXTRA_REQUEST_ID, requestId),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val denyIntent = PendingIntent.getService(
                this,
                requestId * 2 + 2,
                Intent(this, MonitorService::class.java)
                    .setAction(ACTION_DENY_SHOT)
                    .putExtra(EXTRA_REQUEST_ID, requestId),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val notification = Notification.Builder(this, CHANNEL_ALERTS)
                .setSmallIcon(R.drawable.ic_stat_monitor)
                .setContentTitle("截图请求")
                .setContentText("对方请求查看你当前的画面，是否同意？")
                .setStyle(Notification.BigTextStyle().bigText("对方请求查看你当前的画面。同意后会截取当前屏幕并发送，拒绝则不会截图。"))
                .setAutoCancel(true)
                .setOngoing(false)
                .setCategory(Notification.CATEGORY_MESSAGE)
                .setContentIntent(openAppIntent())
                .addAction(
                    Notification.Action.Builder(
                        Icon.createWithResource(this, R.drawable.ic_stat_monitor),
                        "同意",
                        approveIntent,
                    ).build()
                )
                .addAction(
                    Notification.Action.Builder(
                        Icon.createWithResource(this, R.drawable.ic_stat_monitor),
                        "拒绝",
                        denyIntent,
                    ).build()
                )
                .build()
            nm.notify(shotNotificationId(requestId), notification)
        } catch (t: Throwable) {
            pendingShotRequests.remove(requestId)
            sendWsResult(requestId, false, "弹出截图确认失败: ${t.message}")
        }
    }

    private fun approveShotRequest(requestId: Int) {
        if (!pendingShotRequests.remove(requestId)) return
        cancelShotNotification(requestId)
        if (mediaProjection == null || imageReader == null) {
            sendWsResult(requestId, false, "画面共享已关闭")
            return
        }
        captureAndUpload(requestId, 0)
    }

    private fun denyShotRequest(requestId: Int) {
        if (!pendingShotRequests.remove(requestId)) return
        cancelShotNotification(requestId)
        sendWsResult(requestId, false, "对方拒绝了截图")
    }

    private fun cancelShotNotification(requestId: Int) {
        try {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(shotNotificationId(requestId))
        } catch (_: Throwable) {
        }
    }

    private fun failPendingShotRequests(reason: String) {
        if (pendingShotRequests.isEmpty()) return
        val ids = pendingShotRequests.toList()
        pendingShotRequests.clear()
        for (id in ids) {
            cancelShotNotification(id)
            sendWsResult(id, false, reason)
        }
    }

    private fun captureAndUpload(requestId: Int, attempt: Int) {
        val reader = imageReader
        if (reader == null || mediaProjection == null) {
            sendWsResult(requestId, false, "画面共享已关闭")
            return
        }
        var image: Image? = null
        try {
            image = reader.acquireLatestImage()
        } catch (_: Throwable) {
        }
        if (image == null) {
            if (attempt < 6) {
                mainHandler.postDelayed({ captureAndUpload(requestId, attempt + 1) }, 150L)
            } else {
                sendWsResult(requestId, false, "暂无画面帧")
            }
            return
        }
        try {
            val plane = image.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * image.width
            val rawWidth = image.width + rowPadding / pixelStride
            val raw = Bitmap.createBitmap(rawWidth, image.height, Bitmap.Config.ARGB_8888)
            raw.copyPixelsFromBuffer(buffer)
            val cropped = Bitmap.createBitmap(raw, 0, 0, image.width, image.height)
            if (raw !== cropped) raw.recycle()
            val maxWidth = 1280
            val finalBitmap = if (cropped.width > maxWidth) {
                val newHeight = (cropped.height * (maxWidth.toFloat() / cropped.width)).toInt().coerceAtLeast(1)
                val scaled = Bitmap.createScaledBitmap(cropped, maxWidth, newHeight, true)
                cropped.recycle()
                scaled
            } else {
                cropped
            }
            val out = ByteArrayOutputStream()
            finalBitmap.compress(Bitmap.CompressFormat.JPEG, 70, out)
            val width = finalBitmap.width
            val height = finalBitmap.height
            finalBitmap.recycle()
            uploadScreenshot(requestId, out.toByteArray(), width, height)
        } catch (t: Throwable) {
            sendWsResult(requestId, false, "截图处理失败: ${t.message}")
        } finally {
            try {
                image.close()
            } catch (_: Throwable) {
            }
        }
    }

    private fun uploadScreenshot(requestId: Int, bytes: ByteArray, width: Int, height: Int) {
        if (serverUrl.isEmpty() || token.isEmpty()) {
            sendWsResult(requestId, false, "未配置服务器")
            return
        }
        val url = "$serverUrl/api/v1/device/screenshot?request_id=$requestId" +
            "&captured_at=${nowSec()}&width=$width&height=$height"
        val request = try {
            Request.Builder()
                .url(url)
                .header("X-Device-Token", token)
                .post(bytes.toRequestBody(IMAGE_MEDIA))
                .build()
        } catch (t: Throwable) {
            sendWsResult(requestId, false, "上传构造失败: ${t.message}")
            return
        }
        client.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: java.io.IOException) {
                mainHandler.post {
                    lastError = "截图上传失败: ${e.message}"
                    sendWsResult(requestId, false, "上传失败: ${e.message}")
                    publishStatus()
                }
            }

            override fun onResponse(call: Call, response: Response) {
                response.use { r ->
                    mainHandler.post {
                        if (r.isSuccessful) {
                            lastScreenshotTsSec = nowSec().toLong()
                            lastError = null
                            sendWsResult(requestId, true)
                        } else {
                            lastError = "截图上传 HTTP ${r.code}"
                            sendWsResult(requestId, false, "HTTP ${r.code}")
                        }
                        publishStatus()
                    }
                }
            }
        })
    }

    // -----------------------------------------------------------------------
    // Notifications
    // -----------------------------------------------------------------------

    private fun createNotificationChannels() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val serviceChannel = NotificationChannel(
            CHANNEL_SERVICE,
            "监测服务",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "常驻显示设备监测运行状态"
            setShowBadge(false)
        }
        nm.createNotificationChannel(serviceChannel)
        val alertChannel = NotificationChannel(
            CHANNEL_ALERTS,
            "消息通知",
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = "来自监看端的消息通知"
            enableVibration(true)
        }
        nm.createNotificationChannel(alertChannel)
    }

    private fun openAppIntent(route: String? = null): PendingIntent {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            if (route != null) putExtra("open_tab", route)
        }
        return PendingIntent.getActivity(
            this,
            if (route == "notifications") 31 else 0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun fmtClock(tsSec: Long): String {
        if (tsSec <= 0L) return "—"
        return try {
            java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()).format(java.util.Date(tsSec * 1000L))
        } catch (_: Throwable) {
            "—"
        }
    }

    private fun buildServiceNotification(): Notification {
        val paused = PauseState.isPaused(this)
        val sharing = mediaProjection != null && !paused
        val remain = if (sharing) max(0L, (shareDeadlineMs - System.currentTimeMillis()) / 1000L) else 0L
        val title = when {
            paused -> "已暂停共享"
            sharing -> "画面共享中"
            else -> "正在共享"
        }
        val text = buildString {
            if (paused) {
                append(PauseState.pauseLabel(this@MonitorService))
                append(" · ")
                append(if (wsConnected) "已连接" else "离线/连接中")
            } else {
                append(if (wsConnected) "正在共享 · 已连接" else "正在共享 · 连接中")
                append(" · 最近同步 ")
                append(fmtClock(if (lastSyncAtSec > 0) lastSyncAtSec else lastHeartbeatTsSec))
            }
            if (sharing) {
                append(" · 画面共享(")
                append(remain / 60)
                append("分")
                append(remain % 60)
                append("秒)")
            }
        }
        val builder = Notification.Builder(this, CHANNEL_SERVICE)
            .setSmallIcon(R.drawable.ic_stat_monitor)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openAppIntent())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
        try {
            val toggleIntent = PendingIntent.getService(
                this,
                20,
                Intent(this, MonitorService::class.java).setAction(ACTION_TOGGLE_PAUSE),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_stat_monitor),
                    if (paused) "恢复共享" else "暂停共享",
                    toggleIntent,
                ).build()
            )
            val quickIntent = PendingIntent.getActivity(
                this,
                21,
                Intent(this, MainActivity::class.java).apply {
                    action = MainActivity.ACTION_QUICK_RECORD
                    flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_stat_monitor),
                    "快速记录",
                    quickIntent,
                ).build()
            )
        } catch (_: Throwable) {
        }
        return builder.build()
    }

    private fun startForegroundCompat(includeProjection: Boolean) {
        val notification = buildServiceNotification()
        if (includeProjection) {
            val types = ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            startForeground(NOTIF_ID, notification, types)
            projectionTypeAdded = true
        } else if (projectionTypeAdded) {
            val types = ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            startForeground(NOTIF_ID, notification, types)
        } else {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        }
    }

    private fun updateServiceNotification() {
        if (!monitoringStarted) return
        try {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID, buildServiceNotification())
        } catch (_: Throwable) {
        }
    }

    private fun showAlertNotification(title: String, body: String, route: String? = null, fixedId: Int? = null) {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val notification = Notification.Builder(this, CHANNEL_ALERTS)
            .setSmallIcon(R.drawable.ic_stat_monitor)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setContentIntent(openAppIntent(route))
            .build()
        val id = fixedId ?: (2000 + (System.currentTimeMillis() % 100000).toInt())
        try {
            nm.notify(id, notification)
        } catch (_: Throwable) {
        }
    }

    // -----------------------------------------------------------------------
    // Status / helpers
    // -----------------------------------------------------------------------

    private fun publishStatus() {
        val remain = if (shareDeadlineMs > System.currentTimeMillis()) {
            (shareDeadlineMs - System.currentTimeMillis()) / 1000L
        } else {
            0L
        }
        val paused = PauseState.isPaused(this)
        status = mapOf(
            "running" to isRunning,
            "ws_connected" to wsConnected,
            "sharing" to (mediaProjection != null && !paused),
            "share_remaining_sec" to remain,
            "last_location_ts" to lastLocationTsSec,
            "last_usage_pkg" to (lastUsagePackage ?: ""),
            "last_usage_app" to (lastUsageAppName ?: ""),
            "last_heartbeat_ts" to lastHeartbeatTsSec,
            "last_screenshot_ts" to lastScreenshotTsSec,
            "last_sync_ts" to lastSyncAtSec,
            "outbox" to outboxSize(),
            "last_error" to (lastError ?: ""),
            "last_location_error" to (lastLocationError ?: ""),
            "device_id" to (deviceId ?: 0),
            "server_url" to serverUrl,
            "usage_access" to hasUsageAccess(),
            "background_location" to (checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED),
            "paused" to paused,
            "pause_remaining_sec" to PauseState.pauseRemainingSec(this),
            "location_only" to PauseState.isLocationOnly(this),
            "schedule_enabled" to prefs.getBoolean("schedule_enabled", false),
            "schedule_start_min" to prefs.getInt("schedule_start_min", 7 * 60),
            "schedule_end_min" to prefs.getInt("schedule_end_min", 23 * 60),
            "manual_status" to (prefs.getString("manual_status", "") ?: ""),
            "notification_listener" to MediaNotificationListener.isEnabled(this),
            "media_title" to (prefs.getString("media_title", "") ?: ""),
            "media_artist" to (prefs.getString("media_artist", "") ?: ""),
            "media_playing" to prefs.getBoolean("media_playing", false),
            "share_queue" to ShareUploader.listPending(this).size,
        )
    }

    private fun nowSec(): Double = System.currentTimeMillis() / 1000.0

    private fun batteryLevel(): Int {
        return try {
            val intent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
            if (level >= 0 && scale > 0) level * 100 / scale else -1
        } catch (_: Throwable) {
            -1
        }
    }

    private fun isCharging(): Boolean {
        return try {
            val intent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val plugged = intent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
            plugged != 0
        } catch (_: Throwable) {
            false
        }
    }

    private fun isInteractive(): Boolean {
        return try {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            pm.isInteractive
        } catch (_: Throwable) {
            false
        }
    }

    private fun networkType(): String {
        return try {
            val cm = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
            val network = cm.activeNetwork ?: return "none"
            val caps = cm.getNetworkCapabilities(network) ?: return "none"
            when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
                else -> "other"
            }
        } catch (_: Throwable) {
            "unknown"
        }
    }

    private fun appVersion(): String {
        return try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: ""
        } catch (_: Throwable) {
            ""
        }
    }

}
