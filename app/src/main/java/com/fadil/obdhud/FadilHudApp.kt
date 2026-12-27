package com.fadil.obdhud

import android.app.Application
import com.fadil.obdhud.diagnostics.RuntimeHealthMonitor

/**
 * Application khởi chạy sớm nhất của Fadil-HUD-DNT:
 * Gắn bộ bắt lỗi thực tế toàn cục & cơ chế tự bật Safe Mode chống vòng lặp văng app trên đầu Android RAM 2GB.
 */
class FadilHudApp : Application() {
    override fun onCreate() {
        super.onCreate()
        RuntimeHealthMonitor.installCrashHandler(this)
    }
}
