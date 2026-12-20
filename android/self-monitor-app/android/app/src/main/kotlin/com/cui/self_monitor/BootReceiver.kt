// SPDX-License-Identifier: MIT
package com.cui.self_monitor

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED &&
            intent.action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            return
        }
        val prefs = context.getSharedPreferences("monitor_prefs", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("enabled", false)) return
        if ((prefs.getString("server_url", "") ?: "").isBlank() ||
            (prefs.getString("token", "") ?: "").isBlank()
        ) {
            return
        }
        if (context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            return
        }
        try {
            val i = Intent(context, MonitorService::class.java).setAction(MonitorService.ACTION_START)
            context.startForegroundService(i)
        } catch (_: Throwable) {
        }
    }
}
