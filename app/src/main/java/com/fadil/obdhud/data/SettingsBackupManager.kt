package com.fadil.obdhud.data

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * Sao lưu & khôi phục toàn bộ cài đặt app (SharedPreferences) ra tệp JSON cục bộ
 * tại filesDir/backups/fadil_hud_settings_backup.json.
 */
object SettingsBackupManager {

    private const val PREF_NAME = "fadil_obd_hud_prefs"
    private const val BACKUP_FILE = "fadil_hud_settings_backup.json"

    fun getBackupFile(context: Context): File {
        val dir = File(context.applicationContext.filesDir, "backups").apply { mkdirs() }
        return File(dir, BACKUP_FILE)
    }

    fun exportToJson(context: Context): Result<File> = runCatching {
        val sp = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val root = JSONObject()
        sp.all.forEach { (k, v) ->
            when (v) {
                is Boolean, is Int, is Long, is Float, is Double, is String -> root.put(k, v)
            }
        }
        val outFile = getBackupFile(context)
        outFile.writeText(root.toString(2), Charsets.UTF_8)
        outFile
    }

    fun importFromJson(context: Context): Result<Int> = runCatching {
        val file = getBackupFile(context)
        if (!file.exists()) {
            throw IllegalStateException("Chưa có tệp sao lưu nào trên máy.")
        }
        val root = JSONObject(file.readText(Charsets.UTF_8))
        val sp = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val editor = sp.edit()
        var count = 0
        val keys = root.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            when (val v = root.get(k)) {
                is Boolean -> { editor.putBoolean(k, v); count++ }
                is Int -> { editor.putInt(k, v); count++ }
                is Long -> { editor.putLong(k, v); count++ }
                is Double -> {
                    // SharedPreferences dùng Float cho ngưỡng điện áp/ODO
                    if (k in setOf("volt_running_min", "volt_running_max", "volt_acc_min", "volt_hyst", "total_odo_km", "last_oil_km", "last_cvt_km", "last_cranking_volt", "tts_speech_rate", "tts_pitch", "fuel_ve_mult", "saved_home_lat", "saved_home_lon", "saved_work_lat", "saved_work_lon")) {
                        editor.putFloat(k, v.toFloat())
                    } else {
                        editor.putLong(k, v.toLong())
                    }
                    count++
                }
                is String -> { editor.putString(k, v); count++ }
            }
        }
        editor.apply()
        count
    }
}
