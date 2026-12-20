// SPDX-License-Identifier: MIT
package com.cui.self_monitor

import android.content.Context
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class ApiResult(val ok: Boolean, val status: Int, val data: JSONObject?, val error: String?) {
    fun toMap(): Map<String, Any?> = mapOf(
        "ok" to ok,
        "status" to status,
        "data" to data?.let { JsonUtil.toMap(it) },
        "error" to error,
    )
}

object JsonUtil {
    fun toMap(obj: JSONObject?): Map<String, Any?> {
        if (obj == null) return emptyMap()
        val out = HashMap<String, Any?>()
        val it = obj.keys()
        while (it.hasNext()) {
            val k = it.next()
            val v = obj.opt(k)
            out[k] = when (v) {
                is JSONObject -> toMap(v)
                is org.json.JSONArray -> toList(v)
                JSONObject.NULL -> null
                else -> v
            }
        }
        return out
    }

    fun toList(arr: org.json.JSONArray?): List<Any?> {
        if (arr == null) return emptyList()
        val out = ArrayList<Any?>()
        for (i in 0 until arr.length()) {
            val v = arr.opt(i)
            out.add(
                when (v) {
                    is JSONObject -> toMap(v)
                    is org.json.JSONArray -> toList(v)
                    JSONObject.NULL -> null
                    else -> v
                }
            )
        }
        return out
    }
}

object AppApi {
    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(45, TimeUnit.SECONDS)
        .build()

    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

    fun baseUrl(context: Context): String =
        (PauseState.prefs(context).getString("server_url", "") ?: "").trim().trimEnd('/')

    fun token(context: Context): String =
        (PauseState.prefs(context).getString("token", "") ?: "").trim()

    fun request(
        context: Context,
        method: String,
        path: String,
        body: JSONObject? = null,
        ownerAuth: Boolean = true,
        authToken: String? = null,
        timeoutScale: Long = 1,
    ): ApiResult {
        val base = baseUrl(context)
        val tok = authToken ?: token(context)
        if (base.isEmpty()) return ApiResult(false, 0, null, "未配置服务器地址")
        val builder = Request.Builder().url(base + path)
        if (ownerAuth && tok.isNotEmpty()) builder.header("X-Device-Token", tok)
        val reqBody = if (body != null) body.toString().toRequestBody(JSON_MEDIA)
        else if (method == "POST" || method == "PUT" || method == "PATCH") "{}".toRequestBody(JSON_MEDIA)
        else null
        builder.method(method, reqBody)
        return try {
            client.newCall(builder.build()).execute().use { resp ->
                val txt = resp.body?.string() ?: ""
                val jo = try {
                    if (txt.isNotBlank()) JSONObject(txt) else null
                } catch (_: Throwable) {
                    null
                }
                val err = if (resp.isSuccessful) null
                else (jo?.optString("detail")?.takeIf { it.isNotBlank() } ?: "HTTP ${resp.code}")
                ApiResult(resp.isSuccessful, resp.code, jo, err)
            }
        } catch (e: Throwable) {
            ApiResult(false, 0, null, e.message ?: "网络错误")
        }
    }

    fun getJson(context: Context, path: String, ownerAuth: Boolean = true): ApiResult =
        request(context, "GET", path, null, ownerAuth)

    fun postJson(context: Context, path: String, body: JSONObject, ownerAuth: Boolean = true): ApiResult =
        request(context, "POST", path, body, ownerAuth)

    fun putJson(context: Context, path: String, body: JSONObject, ownerAuth: Boolean = true): ApiResult =
        request(context, "PUT", path, body, ownerAuth)

    fun delete(context: Context, path: String, ownerAuth: Boolean = true): ApiResult =
        request(context, "DELETE", path, null, ownerAuth)
}
