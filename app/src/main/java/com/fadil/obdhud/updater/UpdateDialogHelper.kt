package com.fadil.obdhud.updater

import android.view.LayoutInflater
import android.view.View
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.fadil.obdhud.R
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.io.File

/**
 * Hộp thoại cập nhật có thể thu gọn, đồng bộ trực tiếp thanh tiến trình với AppUpdater.state.
 */
object UpdateDialogHelper {

    fun show(activity: AppCompatActivity) {
        val view = LayoutInflater.from(activity).inflate(R.layout.dialog_update, null)
        val tvVersion = view.findViewById<TextView>(R.id.tvUpdateVersion)
        val tvChangelog = view.findViewById<TextView>(R.id.tvUpdateChangelog)
        val pbProgress = view.findViewById<ProgressBar>(R.id.pbUpdateProgress)
        val tvStatus = view.findViewById<TextView>(R.id.tvUpdateDialogStatus)

        val dialog = AlertDialog.Builder(activity)
            .setTitle("Cập nhật Fadil HUD - DNT")
            .setView(view)
            .setNegativeButton("Thu gọn", null)
            .setPositiveButton("Tải & Cập nhật", null)
            .create()

        var collectJob: Job? = null

        dialog.setOnShowListener {
            val positiveBtn = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            collectJob = activity.lifecycleScope.launch {
                AppUpdater.state.collect { st ->
                    val rel = st.release
                    if (rel != null) {
                        tvVersion.text = "Phiên bản mới: v${rel.versionName}"
                        tvChangelog.text = rel.changelogClean
                    }
                    tvStatus.text = st.statusMessage

                    when (st.phase) {
                        UpdatePhase.DOWNLOADING -> {
                            pbProgress.visibility = View.VISIBLE
                            pbProgress.isIndeterminate = st.progressPercent == 0
                            pbProgress.progress = st.progressPercent
                            positiveBtn.text = "Đang tải (${st.progressPercent}%)..."
                            positiveBtn.isEnabled = false
                        }
                        UpdatePhase.READY_TO_INSTALL -> {
                            pbProgress.visibility = View.VISIBLE
                            pbProgress.isIndeterminate = false
                            pbProgress.progress = 100
                            positiveBtn.text = "Cài đặt ngay"
                            positiveBtn.isEnabled = true
                            positiveBtn.setOnClickListener {
                                val path = st.apkFilePath ?: return@setOnClickListener
                                AppUpdater.launchInstaller(activity, File(path))
                            }
                        }
                        UpdatePhase.AVAILABLE, UpdatePhase.ERROR -> {
                            pbProgress.visibility = View.GONE
                            positiveBtn.text = "Tải & Cập nhật"
                            positiveBtn.isEnabled = true
                            positiveBtn.setOnClickListener {
                                AppUpdater.startDownloadNow(activity)
                            }
                        }
                        else -> {
                            pbProgress.visibility = View.GONE
                        }
                    }
                }
            }
        }

        dialog.setOnDismissListener {
            collectJob?.cancel()
            collectJob = null
        }

        dialog.show()
    }
}
