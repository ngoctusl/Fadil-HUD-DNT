package com.fadil.obdhud.assistant

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import com.fadil.obdhud.service.ObdForegroundService

/**
 * Activity trong suốt, tự đóng tức thì để thay thế trực tiếp Kiki Auto / Google Assistant
 * khi bấm nút Giọng nói trên vô lăng (ACTION_ASSIST / ACTION_VOICE_ASSIST / ACTION_VOICE_COMMAND).
 * Không bật giao diện che Vietmap Live — kích thẳng ACTION_PUSH_TO_TALK chạy ngầm!
 */
class VoiceTriggerActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        triggerPushToTalkAndFinish()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        triggerPushToTalkAndFinish()
    }

    private fun triggerPushToTalkAndFinish() {
        runCatching {
            val svc = Intent(this, ObdForegroundService::class.java).apply {
                action = ObdForegroundService.ACTION_PUSH_TO_TALK
            }
            if (ObdForegroundService.isRunning || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                startService(svc)
            } else {
                startForegroundService(svc)
            }
        }
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }
}
