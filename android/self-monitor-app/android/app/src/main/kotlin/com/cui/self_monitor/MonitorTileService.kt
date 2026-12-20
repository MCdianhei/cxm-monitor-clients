// SPDX-License-Identifier: MIT
package com.cui.self_monitor

import android.content.ComponentName
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/** Quick Settings tile: one-tap pause / resume sharing. */
class MonitorTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        updateTile()
    }

    override fun onClick() {
        super.onClick()
        PauseState.togglePause(this)
        MonitorService.notifyPauseChanged(this)
        updateTile()
        MonitorWidgetProvider.refresh(this)
    }

    private fun updateTile() {
        val tile: Tile = qsTile ?: return
        val paused = PauseState.isPaused(this)
        tile.label = if (paused) "恢复共享" else "暂停共享"
        tile.state = if (paused) Tile.STATE_INACTIVE else Tile.STATE_ACTIVE
        if (Build.VERSION.SDK_INT >= 29) {
            tile.subtitle = if (paused) "已暂停" else "正在共享"
        }
        try {
            tile.icon = Icon.createWithResource(this, R.drawable.ic_stat_monitor)
        } catch (_: Throwable) {
        }
        tile.updateTile()
    }

    companion object {
        fun requestTileUpdate(context: android.content.Context) {
            try {
                requestListeningState(context, ComponentName(context, MonitorTileService::class.java))
            } catch (_: Throwable) {
            }
        }
    }
}
