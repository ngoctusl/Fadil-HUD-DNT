package com.fadil.obdhud.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.fadil.obdhud.data.PrefsManager
import com.fadil.obdhud.service.ObdForegroundService

/**
 * Tự động khởi chạy Foreground Service khi màn hình Android ô tô khởi động (hoặc bật ACC).
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val validActions = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            "android.intent.action.QUICKBOOT_POWERON",
            "com.htc.intent.action.QUICKBOOT_POWERON"
        )
        if (action !in validActions) return

        val prefs = PrefsManager(context)
        if (!prefs.autoStartOnBoot) return

        val serviceIntent = Intent(context, ObdForegroundService::class.java).apply {
            this.action = ObdForegroundService.ACTION_START
        }
        runCatching {
            ContextCompat.startForegroundService(context, serviceIntent)
        }
    }
}
