package com.fadil.obdhud.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.fadil.obdhud.data.PrefsManager
import com.fadil.obdhud.service.ObdForegroundService

/**
 * Tự động khởi chạy Foreground Service & phát lời chào khi mở chìa khóa (ACC ON)
 * hoặc khởi động nguội trên màn hình Android ô tô OXPRO X360 (FYT / UIS7862).
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val validActions = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            "android.intent.action.QUICKBOOT_POWERON",
            "com.htc.intent.action.QUICKBOOT_POWERON",
            "autochips.intent.action.QB_POWERON",
            "com.syu.ms.acc_on",
            "com.syu.ms.power_on",
            "com.fyt.acc.on",
            "com.fyt.boot.ACCON",
            "com.android.fyt.acc.on",
            "android.intent.action.ACC_ON",
            "com.car.acc.on",
            "com.microntek.bootcheck",
            Intent.ACTION_MY_PACKAGE_REPLACED
        )
        if (action !in validActions) return

        // Trên Android Direct Boot (ACTION_LOCKED_BOOT_COMPLETED trước khi mở khóa),
        // SharedPreferences mã hóa CE chưa sẵn sàng và sẽ ném IllegalStateException.
        val autoStart = runCatching { PrefsManager(context).autoStartOnBoot }.getOrElse { return }
        if (!autoStart) return

        val serviceIntent = Intent(context, ObdForegroundService::class.java).apply {
            this.action = ObdForegroundService.ACTION_ACC_WAKE
        }
        runCatching {
            ContextCompat.startForegroundService(context, serviceIntent)
        }
    }
}
