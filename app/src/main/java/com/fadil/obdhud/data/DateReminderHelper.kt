package com.fadil.obdhud.data

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Hỗ trợ phân tích ngày hạn đăng kiểm / bảo hiểm TNDS (dd/MM/yyyy hoặc yyyy-MM-dd)
 * và tính số ngày còn lại để nhắc giọng nói trước 15 / 7 / 3 ngày hoặc quá hạn.
 */
object DateReminderHelper {

    fun parseDateOrNull(raw: String): Date? {
        val cleaned = raw.trim()
        if (cleaned.isBlank()) return null
        val patterns = listOf("dd/MM/yyyy", "d/M/yyyy", "yyyy-MM-dd", "dd-MM-yyyy")
        for (p in patterns) {
            val fmt = SimpleDateFormat(p, Locale.US).apply { isLenient = false }
            val parsed = runCatching { fmt.parse(cleaned) }.getOrNull()
            if (parsed != null) return parsed
        }
        return null
    }

    fun daysRemaining(raw: String): Int? {
        val target = parseDateOrNull(raw) ?: return null
        val todayCal = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val targetCal = Calendar.getInstance().apply {
            time = target
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val diffMs = targetCal.timeInMillis - todayCal.timeInMillis
        return TimeUnit.MILLISECONDS.toDays(diffMs).toInt()
    }

    fun formatCountdownLabel(label: String, rawDate: String): String {
        val days = daysRemaining(rawDate) ?: return "$label: Chưa nhập (vd: 25/06/2027)"
        return when {
            days < 0 -> "$label: ĐÃ QUÁ HẠN ${-days} ngày ($rawDate)"
            days == 0 -> "$label: HẾT HẠN HÔM NAY ($rawDate)"
            else -> "$label: Còn $days ngày ($rawDate)"
        }
    }

    fun buildDueVoiceReminder(label: String, rawDate: String): String? {
        val days = daysRemaining(rawDate) ?: return null
        return when {
            days < 0 -> "Chú ý, $label của xe đã quá hạn ${-days} ngày."
            days == 0 -> "Chú ý, $label của xe hết hạn ngay hôm nay."
            days <= 3 -> "Nhắc nhở quan trọng: $label chỉ còn $days ngày nữa là hết hạn."
            days <= 7 -> "Nhắc nhở: $label còn $days ngày nữa đến hạn."
            days <= 15 -> "Nhắc sớm: $label còn $days ngày nữa đến hạn."
            else -> null
        }
    }
}
