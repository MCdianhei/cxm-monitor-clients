// SPDX-License-Identifier: MIT
package com.cui.self_monitor

import android.Manifest
import android.app.Activity
import android.app.AppOpsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

class MainActivity : FlutterActivity() {

    companion object {
        private const val CHANNEL = "com.cui.self_monitor/native"
        private const val REQ_BASIC = 2001
        private const val REQ_BG = 2002
        private const val REQ_SHARE = 2003
        private const val REQ_NOTIF = 2004
        private const val REQ_ACTIVITY = 2005
        private const val REQ_SCAN = 2006
        const val ACTION_QUICK_RECORD = "com.cui.self_monitor.QUICK_RECORD"
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var scanResult: MethodChannel.Result? = null

    private fun prefs() = getSharedPreferences("monitor_prefs", Context.MODE_PRIVATE)

    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    /** Handles share-sheet text/image, quick-record shortcut and notification deep links. */
    private fun handleIntent(intent: Intent?) {
        if (intent == null) return
        try {
            when (intent.action) {
                Intent.ACTION_SEND -> {
                    val type = intent.type ?: ""
                    if (type.startsWith("image/")) {
                        val uri: Uri? = if (Build.VERSION.SDK_INT >= 33) {
                            intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                        } else {
                            @Suppress("DEPRECATION")
                            intent.getParcelableExtra(Intent.EXTRA_STREAM)
                        }
                        if (uri != null) {
                            val file = copySharedImage(uri, type)
                            if (file != null) {
                                prefs().edit().putString(
                                    "pending_share",
                                    JSONObject().put("type", "image").put("imagePath", file.absolutePath).toString()
                                ).apply()
                            }
                        }
                    } else {
                        val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
                            ?: intent.getStringExtra(Intent.EXTRA_TEXT) ?: ""
                        val subject = intent.getStringExtra(Intent.EXTRA_SUBJECT) ?: ""
                        if (text.isNotBlank() || subject.isNotBlank()) {
                            val content = if (subject.isNotBlank() && !text.contains(subject)) "$subject\n\n$text" else text
                            prefs().edit().putString(
                                "pending_share",
                                JSONObject().put("type", "text").put("text", content).toString()
                            ).apply()
                        }
                    }
                }
                ACTION_QUICK_RECORD -> {
                    prefs().edit().putString("pending_route", "quick_record").apply()
                }
                else -> {
                    val openTab = intent.getStringExtra("open_tab")
                    if (!openTab.isNullOrBlank()) {
                        prefs().edit().putString("pending_route", openTab).apply()
                    }
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun copySharedImage(uri: Uri, mime: String): File? {
        return try {
            val dir = File(filesDir, "shared_in").apply { mkdirs() }
            val ext = when {
                mime.contains("png") -> "png"
                mime.contains("webp") -> "webp"
                else -> "jpg"
            }
            val dest = File(dir, "share_${System.currentTimeMillis()}.$ext")
            contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(dest).use { out -> input.copyTo(out) }
            } ?: return null
            dest
        } catch (_: Throwable) {
            null
        }
    }

    private fun runAsync(result: MethodChannel.Result, work: () -> Any?) {
        Thread {
            val out = try {
                work()
            } catch (t: Throwable) {
                mapOf("ok" to false, "error" to (t.message ?: "unknown error"))
            }
            mainHandler.post { result.success(out) }
        }.start()
    }

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, CHANNEL).setMethodCallHandler { call, result ->
            try {
                handleCall(call, result)
            } catch (t: Throwable) {
                result.error("EXCEPTION", t.message ?: "unknown error", null)
            }
        }
    }

    private fun handleCall(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "getConfig" -> {
                val p = prefs()
                result.success(
                    mapOf(
                        "server_url" to (p.getString("server_url", "") ?: ""),
                        "token" to (p.getString("token", "") ?: ""),
                        "ignore_packages" to (p.getString("ignore_packages", "") ?: ""),
                        "device_name" to (p.getString("device_name", "") ?: ""),
                        "device_id" to p.getInt("device_id", 0),
                        "manual_status" to (p.getString("manual_status", "") ?: ""),
                        "location_only" to PauseState.isLocationOnly(this),
                        "schedule_enabled" to p.getBoolean("schedule_enabled", false),
                        "schedule_start_min" to p.getInt("schedule_start_min", 7 * 60),
                        "schedule_end_min" to p.getInt("schedule_end_min", 23 * 60),
                        "paused" to PauseState.isPaused(this),
                        "paused_until" to PauseState.pausedUntil(this),
                    )
                )
            }
            "saveConfig" -> {
                val serverUrl = (call.argument<String>("server_url") ?: "").trim().trimEnd('/')
                val token = (call.argument<String>("token") ?: "").trim()
                val ignore = call.argument<String>("ignore_packages") ?: ""
                val name = call.argument<String>("device_name")
                val editor = prefs().edit()
                    .putString("server_url", serverUrl)
                    .putString("token", token)
                    .putString("ignore_packages", ignore)
                if (name != null) editor.putString("device_name", name)
                editor.apply()
                result.success(true)
            }
            "savePrivacySettings" -> {
                val p = prefs()
                val editor = p.edit()
                if (call.hasArgument("manual_status")) {
                    editor.putString("manual_status", (call.argument<String>("manual_status") ?: "").trim().take(80))
                }
                if (call.hasArgument("location_only")) {
                    editor.putBoolean("location_only", call.argument<Boolean>("location_only") == true)
                }
                if (call.hasArgument("schedule_enabled")) {
                    editor.putBoolean("schedule_enabled", call.argument<Boolean>("schedule_enabled") == true)
                }
                if (call.hasArgument("schedule_start_min")) {
                    editor.putInt("schedule_start_min", (call.argument<Int>("schedule_start_min") ?: 420).coerceIn(0, 1439))
                }
                if (call.hasArgument("schedule_end_min")) {
                    editor.putInt("schedule_end_min", (call.argument<Int>("schedule_end_min") ?: 1380).coerceIn(0, 1439))
                }
                editor.apply()
                MonitorService.notifyPauseChanged(this)
                MonitorWidgetProvider.refresh(this)
                MonitorTileService.requestTileUpdate(this)
                result.success(true)
            }
            "setPaused" -> {
                val mode = call.argument<String>("mode") ?: "toggle"
                when (mode) {
                    "resume" -> PauseState.resume(this)
                    "pause" -> {
                        val minutes = call.argument<Int>("minutes") ?: 0
                        PauseState.pauseForMinutes(this, minutes)
                    }
                    else -> PauseState.togglePause(this)
                }
                MonitorService.notifyPauseChanged(this)
                MonitorWidgetProvider.refresh(this)
                MonitorTileService.requestTileUpdate(this)
                result.success(
                    mapOf(
                        "paused" to PauseState.isPaused(this),
                        "remaining_sec" to PauseState.pauseRemainingSec(this),
                    )
                )
            }
            "getStatus" -> {
                val status = HashMap<String, Any?>()
                status.putAll(MonitorService.status)
                status["running"] = MonitorService.isRunning
                status["paused"] = PauseState.isPaused(this)
                status["share_queue"] = ShareUploader.listPending(this).size
                result.success(status)
            }
            "getPermissions" -> result.success(permissionState())
            "requestBasicPermissions" -> {
                val perms = arrayListOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                )
                if (Build.VERSION.SDK_INT >= 33) perms.add(Manifest.permission.POST_NOTIFICATIONS)
                requestPermissions(perms.toTypedArray(), REQ_BASIC)
                result.success(true)
            }
            "requestNotificationPermission" -> {
                if (Build.VERSION.SDK_INT >= 33) {
                    requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
                }
                result.success(true)
            }
            "requestBackgroundLocation" -> {
                requestPermissions(arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION), REQ_BG)
                result.success(true)
            }
            "requestActivityRecognition" -> {
                if (Build.VERSION.SDK_INT >= 29) {
                    requestPermissions(arrayOf(Manifest.permission.ACTIVITY_RECOGNITION), REQ_ACTIVITY)
                }
                result.success(true)
            }
            "requestCameraPermission" -> {
                requestPermissions(arrayOf(Manifest.permission.CAMERA), 2010)
                result.success(true)
            }
            "openUsageAccess" -> {
                startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
                result.success(true)
            }
            "openNotificationListenerSettings" -> {
                startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                result.success(true)
            }
            "openAppDetails" -> {
                startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
                )
                result.success(true)
            }
            "openUrl" -> {
                val url = call.argument<String>("url") ?: ""
                if (url.isNotBlank()) {
                    try {
                        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                    } catch (_: Throwable) {
                    }
                }
                result.success(true)
            }
            "requestIgnoreBattery" -> {
                try {
                    startActivity(
                        Intent(
                            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:$packageName"),
                        )
                    )
                } catch (_: Throwable) {
                    startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                }
                result.success(true)
            }
            "startMonitor" -> {
                if (!hasFineLocation()) {
                    result.error("PERM", "请先授予定位权限", null)
                    return
                }
                if (Build.VERSION.SDK_INT >= 33 &&
                    checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                ) {
                    result.error("PERM", "请先授予通知权限", null)
                    return
                }
                val p = prefs()
                if ((p.getString("server_url", "") ?: "").isBlank() ||
                    (p.getString("token", "") ?: "").isBlank()
                ) {
                    result.error("CONFIG", "请先配对或保存服务器地址和设备令牌", null)
                    return
                }
                p.edit().putBoolean("enabled", true).apply()
                val intent = Intent(this, MonitorService::class.java).setAction(MonitorService.ACTION_START)
                startForegroundService(intent)
                result.success(true)
            }
            "stopMonitor" -> {
                prefs().edit().putBoolean("enabled", false).apply()
                stopService(Intent(this, MonitorService::class.java))
                result.success(true)
            }
            "startScreenShare" -> {
                if (!MonitorService.isRunning) {
                    result.error("NOT_RUNNING", "请先启动监测服务", null)
                    return
                }
                if (PauseState.isPaused(this)) {
                    result.error("PAUSED", "共享已暂停，请先恢复共享", null)
                    return
                }
                val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                startActivityForResult(mpm.createScreenCaptureIntent(), REQ_SHARE)
                result.success(true)
            }
            "stopScreenShare" -> {
                startService(
                    Intent(this, MonitorService::class.java).setAction(MonitorService.ACTION_STOP_SHARE)
                )
                result.success(true)
            }
            "pairDevice" -> {
                val api = (call.argument<String>("api") ?: "").trim().trimEnd('/')
                val code = (call.argument<String>("code") ?: "").trim()
                val name = call.argument<String>("name") ?: ""
                if (api.isBlank() || code.isBlank()) {
                    result.error("ARG", "请填写服务器地址和配对码", null)
                    return
                }
                runAsync(result) {
                    val body = JSONObject()
                        .put("code", code)
                        .put("name", name)
                        .put("platform", "android")
                        .put("app_version", appVersionName())
                    val res = AppApi.request(this, "POST", "/api/v1/pair", body, ownerAuth = false, authToken = "")
                    if (res.ok && res.data != null) {
                        val token = res.data.optString("token", "")
                        val deviceId = res.data.optInt("device_id", 0)
                        val devName = res.data.optString("name", name)
                        prefs().edit()
                            .putString("server_url", api)
                            .putString("token", token)
                            .putInt("device_id", deviceId)
                            .putString("device_name", devName)
                            .apply()
                        mapOf(
                            "ok" to true, "device_id" to deviceId, "name" to devName,
                            "token" to token, "api" to api,
                        )
                    } else {
                        mapOf("ok" to false, "error" to (res.error ?: "配对失败"))
                    }
                }
            }
            "apiRequest" -> {
                val method = (call.argument<String>("method") ?: "GET").uppercase()
                val path = call.argument<String>("path") ?: ""
                val bodyMap = call.argument<Map<String, Any?>>("body")
                val body = if (bodyMap != null) JSONObject(bodyMap) else null
                runAsync(result) {
                    AppApi.request(this, method, path, body).toMap()
                }
            }
            "scanQrCode" -> {
                if (scanResult != null) {
                    result.error("BUSY", "扫码已在进行中", null)
                    return
                }
                scanResult = result
                startActivityForResult(Intent(this, QrScanActivity::class.java), REQ_SCAN)
            }
            "getPendingShare" -> {
                val raw = prefs().getString("pending_share", "") ?: ""
                if (raw.isBlank()) {
                    result.success(null)
                } else {
                    prefs().edit().remove("pending_share").apply()
                    val obj = try { JSONObject(raw) } catch (_: Throwable) { null }
                    result.success(obj?.let { JsonUtil.toMap(it) })
                }
            }
            "getPendingRoute" -> {
                val route = prefs().getString("pending_route", "") ?: ""
                if (route.isNotBlank()) prefs().edit().remove("pending_route").apply()
                result.success(route.ifBlank { null })
            }
            "uploadSharedImage" -> {
                val title = call.argument<String>("title") ?: ""
                val desc = call.argument<String>("description") ?: ""
                val album = call.argument<String>("album") ?: ""
                val argPath = call.argument<String>("imagePath") ?: ""
                runAsync(result) {
                    val raw = prefs().getString("pending_share", "") ?: ""
                    val obj = try { JSONObject(raw) } catch (_: Throwable) { null }
                    val path = argPath.ifBlank { obj?.optString("imagePath") ?: "" }
                    if (path.isBlank()) return@runAsync mapOf("ok" to false, "queued" to false, "message" to "没有待上传的图片")
                    val r = ShareUploader.uploadImage(this, File(path), title, desc, album)
                    if (r.ok || r.queued) prefs().edit().remove("pending_share").apply()
                    mapOf("ok" to r.ok, "queued" to r.queued, "message" to r.message, "photoId" to r.photoId)
                }
            }
            "getDraftQueue" -> {
                val raw = prefs().getString("draft_outbox", "[]") ?: "[]"
                val arr = try { org.json.JSONArray(raw) } catch (_: Throwable) { org.json.JSONArray() }
                result.success(JsonUtil.toList(arr))
            }
            "enqueueDraftQueue" -> {
                val uid = call.argument<String>("uid") ?: ""
                val arr = try {
                    org.json.JSONArray(prefs().getString("draft_outbox", "[]") ?: "[]")
                } catch (_: Throwable) { org.json.JSONArray() }
                var found = false
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    if (o.optString("uid") == uid) {
                        o.put("title", call.argument<String>("title") ?: "")
                        o.put("summary", call.argument<String>("summary") ?: "")
                        o.put("content", call.argument<String>("content") ?: "")
                        o.put("error", call.argument<String>("error") ?: "")
                        found = true
                    }
                }
                if (!found) {
                    arr.put(
                        JSONObject()
                            .put("uid", uid)
                            .put("title", call.argument<String>("title") ?: "")
                            .put("summary", call.argument<String>("summary") ?: "")
                            .put("content", call.argument<String>("content") ?: "")
                            .put("error", call.argument<String>("error") ?: "网络不可用")
                            .put("created_at", System.currentTimeMillis() / 1000L)
                    )
                }
                while (arr.length() > 30) arr.remove(0)
                prefs().edit().putString("draft_outbox", arr.toString()).apply()
                result.success(true)
            }
            "removeDraftQueue" -> {
                val uid = call.argument<String>("uid") ?: ""
                val arr = try {
                    org.json.JSONArray(prefs().getString("draft_outbox", "[]") ?: "[]")
                } catch (_: Throwable) { org.json.JSONArray() }
                val keep = org.json.JSONArray()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    if (o.optString("uid") != uid) keep.put(o)
                }
                prefs().edit().putString("draft_outbox", keep.toString()).apply()
                result.success(true)
            }
            "getShareQueue" -> result.success(ShareUploader.listPending(this))
            "retryShareQueue" -> {
                runAsync(result) {
                    val remain = ShareUploader.flush(this)
                    mapOf("ok" to true, "remaining" to remain)
                }
            }
            "deletePendingShare" -> {
                ShareUploader.deletePending(this, call.argument<String>("id") ?: "")
                result.success(true)
            }
            "getLastLocation" -> {
                var out: Map<String, Any?> = mapOf("ok" to false)
                try {
                    val lm = getSystemService(LOCATION_SERVICE) as LocationManager
                    val loc = listOfNotNull(
                        lm.getLastKnownLocation(LocationManager.GPS_PROVIDER),
                        lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER),
                        lm.getLastKnownLocation(LocationManager.PASSIVE_PROVIDER),
                    ).maxByOrNull { it.time }
                    if (loc != null) {
                        out = mapOf(
                            "ok" to true, "lat" to loc.latitude, "lon" to loc.longitude,
                            "accuracy" to loc.accuracy.toDouble(), "ts" to loc.time / 1000L,
                        )
                    }
                } catch (_: Throwable) {
                }
                result.success(out)
            }
            else -> result.notImplemented()
        }
    }

    private fun appVersionName(): String {
        return try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: ""
        } catch (_: Throwable) {
            ""
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_SHARE && resultCode == Activity.RESULT_OK && data != null) {
            val intent = Intent(this, MonitorService::class.java)
                .setAction(MonitorService.ACTION_START_SHARE)
                .putExtra("result_code", resultCode)
                .putExtra("data", data)
            startForegroundService(intent)
        } else if (requestCode == REQ_SCAN) {
            val res = scanResult
            scanResult = null
            val text = data?.getStringExtra("text")
            val error = data?.getStringExtra("error")
            if (text != null) res?.success(mapOf("ok" to true, "text" to text))
            else res?.success(mapOf("ok" to false, "error" to (error ?: "已取消扫码")))
        }
    }

    private fun hasFineLocation(): Boolean =
        checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun permissionState(): Map<String, Any> {
        val usage = try {
            val appOps = getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
            appOps.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                packageName,
            ) == AppOpsManager.MODE_ALLOWED
        } catch (_: Throwable) {
            false
        }
        val battery = try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            pm.isIgnoringBatteryOptimizations(packageName)
        } catch (_: Throwable) {
            false
        }
        val activityRecognition = Build.VERSION.SDK_INT < 29 ||
            checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION) == PackageManager.PERMISSION_GRANTED
        return mapOf(
            "fine_location" to (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED),
            "background_location" to (checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED),
            "notifications" to (Build.VERSION.SDK_INT < 33 || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED),
            "usage_access" to usage,
            "battery_ignored" to battery,
            "notification_listener" to MediaNotificationListener.isEnabled(this),
            "activity_recognition" to activityRecognition,
            "camera" to (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED),
            "running" to MonitorService.isRunning,
        )
    }
}
