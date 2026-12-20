// SPDX-License-Identifier: MIT
package com.cui.self_monitor

import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.content.Intent

/**
 * Optional notification-access based media tracker. Only reads the active media
 * session (title / artist / package / playing state); used for "正在听".
 */
class MediaNotificationListener : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        refresh()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        refresh()
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        refresh()
    }

    private fun refresh() {
        try {
            val msm = getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
            val component = ComponentName(this, MediaNotificationListener::class.java)
            val sessions = msm.getActiveSessions(component)
            val now = System.currentTimeMillis()
            val p = getSharedPreferences(PauseState.PREFS, Context.MODE_PRIVATE)
            var best: MediaController? = null
            var playing = false
            for (c in sessions) {
                val state = c.playbackState
                if (state != null && state.state == PlaybackState.STATE_PLAYING) {
                    best = c
                    playing = true
                    break
                }
                if (best == null) best = c
            }
            if (best == null) {
                p.edit().putLong("media_updated_at", now)
                    .putBoolean("media_playing", false)
                    .putString("media_title", "").putString("media_artist", "")
                    .putString("media_source", "").putString("media_package", "")
                    .apply()
                return
            }
            val meta: MediaMetadata? = best.metadata
            val title = meta?.getString(MediaMetadata.METADATA_KEY_TITLE)
                ?: meta?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE) ?: ""
            val artist = meta?.getString(MediaMetadata.METADATA_KEY_ARTIST)
                ?: meta?.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE) ?: ""
            val pkg = best.packageName ?: ""
            val appLabel = try {
                val info = packageManager.getApplicationInfo(pkg, 0)
                packageManager.getApplicationLabel(info).toString()
            } catch (_: Throwable) {
                pkg
            }
            p.edit().putLong("media_updated_at", now)
                .putBoolean("media_playing", playing)
                .putString("media_title", title.take(200))
                .putString("media_artist", artist.take(200))
                .putString("media_source", appLabel.take(80))
                .putString("media_package", pkg)
                .apply()
            try {
                sendBroadcast(Intent(MonitorService.ACTION_MEDIA_CHANGED).setPackage(packageName))
            } catch (_: Throwable) {
            }
        } catch (_: Throwable) {
        }
    }

    companion object {
        fun isEnabled(context: Context): Boolean {
            return try {
                val flat = android.provider.Settings.Secure.getString(
                    context.contentResolver, "enabled_notification_listeners"
                ) ?: return false
                val expected = ComponentName(context, MediaNotificationListener::class.java)
                flat.split(':').mapNotNull { ComponentName.unflattenFromString(it.trim()) }.any {
                    it.packageName == expected.packageName && it.className == expected.className
                }
            } catch (_: Throwable) {
                false
            }
        }
    }
}
