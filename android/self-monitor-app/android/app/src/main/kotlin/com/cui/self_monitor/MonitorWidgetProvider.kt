// SPDX-License-Identifier: MIT
package com.cui.self_monitor

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import org.json.JSONObject

/** Home screen widget: site/likes/message summary + quick draft entry. */
class MonitorWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        updateViews(context, appWidgetManager, appWidgetIds, cachedDashboard(context))
        refresh(context)
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action == ACTION_REFRESH) refresh(context)
    }

    companion object {
        const val ACTION_REFRESH = "com.cui.self_monitor.WIDGET_REFRESH"

        fun cachedDashboard(context: Context): JSONObject? {
            val raw = PauseState.prefs(context).getString("last_dashboard_json", "") ?: ""
            if (raw.isBlank()) return null
            return try { JSONObject(raw) } catch (_: Throwable) { null }
        }

        fun refresh(context: Context) {
            Thread {
                try {
                    if (AppApi.baseUrl(context).isNotEmpty() && AppApi.token(context).isNotEmpty()) {
                        val res = AppApi.getJson(context, "/api/v1/owner/dashboard")
                        if (res.ok && res.data != null) {
                            PauseState.prefs(context).edit()
                                .putString("last_dashboard_json", res.data.toString())
                                .putLong("last_dashboard_at", System.currentTimeMillis() / 1000L)
                                .apply()
                        }
                    }
                } catch (_: Throwable) {
                } finally {
                    try { updateAll(context) } catch (_: Throwable) {}
                }
            }.start()
        }

        fun updateAll(context: Context) {
            try {
                val mgr = AppWidgetManager.getInstance(context)
                val ids = mgr.getAppWidgetIds(ComponentName(context, MonitorWidgetProvider::class.java))
                if (ids != null && ids.isNotEmpty()) {
                    updateViews(context, mgr, ids, cachedDashboard(context))
                }
            } catch (_: Throwable) {
            }
        }

        private fun updateViews(context: Context, mgr: AppWidgetManager, ids: IntArray, data: JSONObject?) {
            val p = PauseState.prefs(context)
            val paused = PauseState.isPaused(context)
            val statusText = if (paused) PauseState.pauseLabel(context) else "正在共享"
            val running = MonitorService.isRunning
            val connected = p.getBoolean("last_ws_connected", false)
            val line1 = statusText + " · " + (if (connected) "已连接" else "离线/连接中")
            val stats = StringBuilder()
            if (data != null) {
                stats.append("访问7天 ").append(data.optInt("visits_7d", 0))
                stats.append(" · 点赞 ").append(data.optInt("total_likes", 0)).append("\n")
                stats.append("待审核 ").append(data.optInt("pending_messages", 0))
                stats.append(" · 草稿 ").append(data.optInt("drafts", 0))
                stats.append(" · 未读 ").append(data.optInt("unread_notifications", 0))
                val q = data.optJSONObject("latest_question")
                val m = data.optJSONObject("latest_message")
                val latest = when {
                    q != null && q.optString("content").isNotBlank() -> "最新提问：" + q.optString("content").take(28)
                    m != null && m.optString("content").isNotBlank() -> "最新留言：" + m.optString("content").take(28)
                    else -> ""
                }
                if (latest.isNotEmpty()) stats.append("\n").append(latest)
            } else {
                stats.append("打开 App 或保持监测服务运行后显示网站摘要")
            }
            if (!running) stats.append("\n监测服务未运行")

            for (id in ids) {
                val views = RemoteViews(context.packageName, R.layout.widget_monitor)
                views.setTextViewText(R.id.widget_status, line1)
                views.setTextViewText(R.id.widget_stats, stats.toString())
                val open = Intent(context, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                }
                val openPi = PendingIntent.getActivity(
                    context, 1, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                views.setOnClickPendingIntent(R.id.widget_root, openPi)
                val quick = Intent(context, MainActivity::class.java).apply {
                    action = MainActivity.ACTION_QUICK_RECORD
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                }
                val quickPi = PendingIntent.getActivity(
                    context, 2, quick, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                views.setOnClickPendingIntent(R.id.widget_quick, quickPi)
                mgr.updateAppWidget(id, views)
            }
        }
    }
}
