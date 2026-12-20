// SPDX-License-Identifier: MIT
package com.cui.self_monitor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream

/** Compresses shared images and uploads to the owner photo endpoint with an offline queue. */
object ShareUploader {
    private const val QUEUE_FILE = "share_outbox.json"

    data class UploadResult(val ok: Boolean, val queued: Boolean, val message: String, val photoId: Long = 0L)

    private fun queueFile(context: Context) = File(context.filesDir, QUEUE_FILE)
    private fun queueDir(context: Context) = File(context.filesDir, "share_outbox").apply { mkdirs() }

    fun listPending(context: Context): List<Map<String, Any?>> {
        val out = ArrayList<Map<String, Any?>>()
        val f = queueFile(context)
        if (!f.isFile) return out
        try {
            val arr = JSONArray(f.readText())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                out.add(
                    mapOf(
                        "id" to o.optString("id"),
                        "title" to o.optString("title"),
                        "description" to o.optString("description"),
                        "album" to o.optString("album"),
                        "error" to o.optString("error"),
                        "created_at" to o.optLong("created_at"),
                    )
                )
            }
        } catch (_: Throwable) {
        }
        return out
    }

    private fun saveQueue(context: Context, arr: JSONArray) {
        try {
            val tmp = File(context.filesDir, "$QUEUE_FILE.tmp")
            tmp.writeText(arr.toString())
            val f = queueFile(context)
            if (!tmp.renameTo(f)) {
                f.writeText(arr.toString()); tmp.delete()
            }
        } catch (_: Throwable) {
        }
    }

    fun enqueue(context: Context, sourceFile: File, title: String, desc: String, album: String, error: String) {
        try {
            val arr = try {
                if (queueFile(context).isFile) JSONArray(queueFile(context).readText()) else JSONArray()
            } catch (_: Throwable) { JSONArray() }
            if (arr.length() >= 30) {
                // drop oldest and its file
                val old = arr.optJSONObject(0)
                val oldPath = old?.optString("file") ?: ""
                if (oldPath.isNotEmpty()) try { File(oldPath).delete() } catch (_: Throwable) {}
                arr.remove(0)
            }
            val id = System.currentTimeMillis().toString() + "_" + (100..999).random()
            val dest = File(queueDir(context), "img_$id.jpg")
            sourceFile.copyTo(dest, overwrite = true)
            arr.put(
                JSONObject()
                    .put("id", id).put("file", dest.absolutePath)
                    .put("title", title).put("description", desc).put("album", album)
                    .put("error", error).put("created_at", System.currentTimeMillis() / 1000L)
            )
            saveQueue(context, arr)
            try { if (sourceFile.absolutePath != dest.absolutePath) sourceFile.delete() } catch (_: Throwable) {}
        } catch (_: Throwable) {
        }
    }

    fun deletePending(context: Context, id: String) {
        try {
            val arr = if (queueFile(context).isFile) JSONArray(queueFile(context).readText()) else return
            val keep = JSONArray()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                if (o.optString("id") == id) {
                    try { File(o.optString("file")).delete() } catch (_: Throwable) {}
                } else keep.put(o)
            }
            saveQueue(context, keep)
        } catch (_: Throwable) {
        }
    }

    private fun encodeImage(file: File, maxSide: Int, quality: Int): String? {
        try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxSide) sample *= 2
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            val decoded = BitmapFactory.decodeFile(file.absolutePath, opts) ?: return null
            val scale = minOf(1f, maxSide.toFloat() / maxOf(decoded.width, decoded.height))
            val w = (decoded.width * scale).toInt().coerceAtLeast(1)
            val h = (decoded.height * scale).toInt().coerceAtLeast(1)
            val scaled = if (w != decoded.width || h != decoded.height) Bitmap.createScaledBitmap(decoded, w, h, true) else decoded
            if (scaled !== decoded) decoded.recycle()
            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)
            scaled.recycle()
            return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        } catch (_: Throwable) {
            return null
        }
    }

    private fun uploadOnce(context: Context, file: File, title: String, desc: String, album: String): Pair<ApiResult, String> {
        val full = encodeImage(file, 1600, 82)
        val thumb = encodeImage(file, 420, 72)
        if (full == null) {
            return ApiResult(false, 400, null, "图片无法解析") to ""
        }
        val body = JSONObject()
            .put("title", title.take(80))
            .put("description", desc.take(300))
            .put("album", album.take(60))
            .put("image_base64", full)
            .put("thumb_base64", thumb ?: "")
        return AppApi.postJson(context, "/api/v1/owner/photos", body) to (full.length.toString() + "/" + (thumb?.length ?: 0))
    }

    fun uploadImage(
        context: Context,
        file: File,
        title: String,
        desc: String,
        album: String,
        queueOnFailure: Boolean = true,
    ): UploadResult {
        if (!file.isFile) return UploadResult(false, false, "图片文件不存在")
        if (PauseState.prefs(context).getString("token", "").isNullOrBlank()) {
            return UploadResult(false, false, "请先配对或配置设备令牌")
        }
        val (res, _) = uploadOnce(context, file, title, desc, album)
        if (res.ok) {
            val pid = res.data?.optJSONObject("photo")?.optLong("id") ?: 0L
            try { file.delete() } catch (_: Throwable) {}
            return UploadResult(true, false, "已上传到照片墙", pid)
        }
        // 4xx other than 401/429 is a permanent rejection; server errors / offline are queued.
        val transient = res.status == 0 || res.status >= 500 || res.status == 401 || res.status == 429
        if (transient && queueOnFailure) {
            enqueue(context, file, title, desc, album, res.error ?: "网络不可用")
            return UploadResult(false, true, "已加入待上传队列：" + (res.error ?: "网络不可用"))
        }
        return UploadResult(false, false, "上传失败：" + (res.error ?: "HTTP ${res.status}"))
    }

    /** Retry queued images (used by UI button and service on reconnect). Returns remaining count. */
    fun flush(context: Context): Int {
        if (PauseState.isPaused(context)) return listPending(context).size
        val f = queueFile(context)
        if (!f.isFile) return 0
        val arr = try { JSONArray(f.readText()) } catch (_: Throwable) { return 0 }
        val keep = JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val file = File(o.optString("file"))
            if (!file.isFile) continue
            val (res, _) = uploadOnce(
                context, file, o.optString("title"), o.optString("description"), o.optString("album")
            )
            if (res.ok) {
                try { file.delete() } catch (_: Throwable) {}
            } else {
                val transient = res.status == 0 || res.status >= 500 || res.status == 401 || res.status == 429
                if (!transient) {
                    try { file.delete() } catch (_: Throwable) {}
                } else {
                    o.put("error", res.error ?: "网络不可用")
                    keep.put(o)
                }
            }
        }
        saveQueue(context, keep)
        return keep.length()
    }
}
