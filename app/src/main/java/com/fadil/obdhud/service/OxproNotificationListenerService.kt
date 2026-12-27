package com.fadil.obdhud.service

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.fadil.obdhud.assistant.CarAppLauncher
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Dịch vụ lắng nghe Thông báo & điều khiển MediaSession sâu trên đầu Android OXPRO X360:
 * - Đọc chính xác tên bài hát, ca sĩ và trạng thái phát của Zing MP3, YouTube, Spotify, Radio...
 * - Điều khiển trực tiếp từng phiên MediaSession (Play/Pause/Stop/Next/Prev theo đúng package).
 * - Ghi nhận tin nhắn/thông báo đến (Zalo, Messenger, SMS, cuộc gọi nhỡ...) để đọc rảnh tay.
 */
class OxproNotificationListenerService : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        isConnected = true
        instance = this
    }

    override fun onListenerDisconnected() {
        isConnected = false
        if (instance === this) instance = null
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val item = sbn ?: return
        val pkg = item.packageName?.trim().orEmpty()
        if (pkg.isBlank() || pkg == packageName || pkg == "android" || pkg == "com.android.systemui") return
        val extras = item.notification?.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        val combined = listOf(title, text).filter { it.isNotBlank() }.joinToString(": ")
        if (combined.length < 3) return
        val appLabel = CarAppLauncher.getAppLabel(this, pkg)
        val now = System.currentTimeMillis()
        val timeStr = synchronized(timeFmtLock) { timeFmt.format(Date(now)) }
        val entry = NotifEntry(pkg, appLabel, combined.take(160), timeStr, now)
        synchronized(notifLock) {
            val dup = recentNotifs.firstOrNull()?.let {
                it.pkg == entry.pkg && it.content == entry.content && (now - it.timeMs) < 15_000L
            } == true
            if (!dup) {
                recentNotifs.addFirst(entry)
                while (recentNotifs.size > 10) recentNotifs.removeLast()
            }
        }
    }

    companion object {
        @Volatile
        var instance: OxproNotificationListenerService? = null
            private set

        @Volatile
        var isConnected: Boolean = false
            private set

        data class NotifEntry(
            val pkg: String,
            val appLabel: String,
            val content: String,
            val timeStr: String,
            val timeMs: Long
        )

        private val notifLock = Any()
        private val recentNotifs = ArrayDeque<NotifEntry>()
        private val timeFmtLock = Any()
        private val timeFmt = SimpleDateFormat("HH:mm", Locale.getDefault())

        fun componentName(context: Context): ComponentName {
            return ComponentName(context.applicationContext, OxproNotificationListenerService::class.java)
        }

        fun getRecentNotifications(limit: Int = 5): List<NotifEntry> {
            synchronized(notifLock) {
                return recentNotifs.take(limit)
            }
        }

        fun getActiveControllers(context: Context): List<MediaController> {
            return runCatching {
                val msm = context.applicationContext.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager
                    ?: return emptyList()
                msm.getActiveSessions(componentName(context)).orEmpty()
            }.getOrDefault(emptyList())
        }

        /**
         * Trả về chuỗi mô tả bài hát đang phát (VD: "Lạc Trôi - Sơn Tùng M-TP (Zing MP3)") hoặc null nếu không có.
         */
        fun isAnyMediaPlayingNow(context: Context): Boolean {
            // Chỉ trả true khi MediaSession thực sự đang phát (STATE_PLAYING), tuyệt đối không bám vào thông báo media đang tạm dừng!
            return runCatching {
                getActiveControllers(context).any { c ->
                    c.playbackState?.state == PlaybackState.STATE_PLAYING
                }
            }.getOrDefault(false)
        }

        fun getActiveMediaSummary(context: Context): String? {
            val controllers = getActiveControllers(context)
            val playing = controllers.firstOrNull { ctrl ->
                val st = ctrl.playbackState?.state
                st == PlaybackState.STATE_PLAYING || st == PlaybackState.STATE_BUFFERING
            } ?: return null
            val meta = playing.metadata
            val title = meta?.getString(MediaMetadata.METADATA_KEY_TITLE)?.trim().orEmpty()
            val artist = meta?.getString(MediaMetadata.METADATA_KEY_ARTIST)?.trim().orEmpty()
            val appLabel = CarAppLauncher.getAppLabel(context, playing.packageName)
            return when {
                title.isNotBlank() && artist.isNotBlank() -> "$title - $artist ($appLabel)"
                title.isNotBlank() -> "$title ($appLabel)"
                else -> appLabel
            }
        }

        /**
         * Kiểm tra chính xác một app nhạc (Zing MP3, YouTube, Spotify...) có đang thực sự phát qua MediaSession không.
         */
        fun isPackagePlaying(context: Context, targetPkg: String): Boolean {
            if (targetPkg.isBlank()) return false
            return getActiveControllers(context).any { ctrl ->
                if (!ctrl.packageName.equals(targetPkg, ignoreCase = true)) return@any false
                val st = ctrl.playbackState?.state
                st == PlaybackState.STATE_PLAYING || st == PlaybackState.STATE_BUFFERING
            }
        }

        /**
         * Gửi lệnh phát trực tiếp vào MediaSession đang tồn tại của đúng package (chạy ẩn 100%).
         */
        fun controlActiveMedia(context: Context, keyCode: Int): Boolean {
            val controllers = getActiveControllers(context)
            if (controllers.isEmpty()) return false
            // Ưu tiên controller đang phát (STATE_PLAYING / STATE_BUFFERING), nếu không có thì điều khiển controller đầu tiên
            val ordered = controllers.sortedByDescending { c ->
                val st = c.playbackState?.state
                when (st) {
                    PlaybackState.STATE_PLAYING -> 3
                    PlaybackState.STATE_BUFFERING -> 2
                    PlaybackState.STATE_PAUSED -> 1
                    else -> 0
                }
            }
            val target = ordered.firstOrNull() ?: return false
            return runCatching {
                when (keyCode) {
                    android.view.KeyEvent.KEYCODE_MEDIA_NEXT -> target.transportControls.skipToNext()
                    android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS -> target.transportControls.skipToPrevious()
                    android.view.KeyEvent.KEYCODE_MEDIA_PAUSE -> target.transportControls.pause()
                    android.view.KeyEvent.KEYCODE_MEDIA_PLAY -> target.transportControls.play()
                    else -> return@runCatching false
                }
                true
            }.getOrDefault(false)
        }

        fun playMediaForPackage(context: Context, targetPkg: String): Boolean {
            if (targetPkg.isBlank()) return false
            var sent = false
            for (ctrl in getActiveControllers(context)) {
                if (ctrl.packageName.equals(targetPkg, ignoreCase = true)) {
                    runCatching {
                        ctrl.transportControls.play()
                        sent = true
                    }
                }
            }
            return sent
        }

        /**
         * Dừng phát MediaSession của đúng 1 package cụ thể (dùng khi tắt Zing MP3, YouTube, Spotify...).
         */
        fun stopMediaForPackage(context: Context, targetPkg: String): Boolean {
            if (targetPkg.isBlank()) return false
            val controllers = getActiveControllers(context)
            var stopped = false
            for (ctrl in controllers) {
                if (ctrl.packageName.equals(targetPkg, ignoreCase = true)) {
                    runCatching {
                        ctrl.transportControls.pause()
                        ctrl.transportControls.stop()
                        stopped = true
                    }
                }
            }
            return stopped
        }
    }
}
