package com.fadil.obdhud.updater

import android.app.job.JobParameters
import android.app.job.JobService
import com.fadil.obdhud.data.PrefsManager

/**
 * Background Worker kiểm tra & tải sẵn bản cập nhật định kỳ ở nền.
 * Tự tránh xung đột nếu Foreground đang kiểm tra hoặc ghi tệp .apk.part.
 */
class UpdateCheckJobService : JobService() {

    override fun onStartJob(params: JobParameters?): Boolean {
        val prefs = PrefsManager(this)
        if (!prefs.autoDownloadUpdate || AppUpdater.isActivelyWorking()) {
            jobFinished(params, false)
            return false
        }
        AppUpdater.checkInBackgroundIfDue(this, forceIgnoreInterval = true)
        jobFinished(params, false)
        return false
    }

    override fun onStopJob(params: JobParameters?): Boolean = false
}
