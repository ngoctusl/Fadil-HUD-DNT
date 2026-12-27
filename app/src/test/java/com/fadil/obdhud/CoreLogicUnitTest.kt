package com.fadil.obdhud

import com.fadil.obdhud.assistant.LocalVoiceCommandRouter
import com.fadil.obdhud.diagnostics.RuntimeHealthMonitor
import com.fadil.obdhud.obd.PidParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/**
 * Bộ kiểm thử tự động JUnit chạy trên GitHub Actions trước mỗi lần xuất bản APK:
 * Đảm bảo các bản vá OBD2 (Fadil / ISO-9141 / ELM327 v2.1), chuẩn hóa giọng nói
 * (tự sửa câu nói nhầm, ngọng Bắc-Nam, nói thiếu, chống fuzzing), và hậu kiểm lệnh báo lỗi về Gemini
 * không bao giờ bị hồi quy lỗi.
 */
class CoreLogicUnitTest {

    @Test
    fun obd2Parser_handlesFadilIso9141AndRejectsGlitches() {
        assertEquals(90, PidParser.parseCoolantTemp("41 05 82"))
        assertEquals(750, PidParser.parseRpm("41 0C 0B B8"))
        assertEquals(60, PidParser.parseSpeed("41 0D 3C"))

        // ISO-9141 Toyota/Honda/Kia BUS INIT ...OK frame
        assertEquals(90, PidParser.parseCoolantTemp("BUS INIT: ...OK\r\n41 05 82"))
        assertTrue(PidParser.isErrorResponse("BUS INIT: ...ERROR"))
        assertFalse(PidParser.isErrorResponse("BUS INIT: ...OK\r\n41 05 82"))

        // Cheap ELM327 v2.1 0xFF glitch rejection
        assertNull(PidParser.parseCoolantTemp("41 05 FF"))
        assertNull(PidParser.parseSpeed("41 0D FF"))
        assertNull(PidParser.parseRpm("41 0C FF FF"))
    }

    @Test
    fun voiceNormalizer_handlesSelfCorrectionLispsTerseAndFuzz() {
        val vi = Locale("vi", "VN")

        // Self-correction ("à nhầm", "không phải")
        val c1 = LocalVoiceCommandRouter.normalizeVietnameseAsrTypos("mở youtube à nhầm mở zing mp3").lowercase(vi)
        assertTrue(c1.contains("zing mp3"))
        assertFalse(c1.contains("youtube"))

        val c2 = LocalVoiceCommandRouter.normalizeVietnameseAsrTypos("chỉ đường về hà nội không phải về sơn la").lowercase(vi)
        assertTrue(c2.contains("chỉ đường") && c2.contains("về sơn la"))
        assertFalse(c2.contains("hà nội"))

        // Regional lisps & misnamed apps
        assertTrue(LocalVoiceCommandRouter.normalizeVietnameseAsrTypos("mở bàn đồ lên").lowercase(vi).contains("bản đồ"))
        assertTrue(LocalVoiceCommandRouter.normalizeVietnameseAsrTypos("tăng âm lường lên").lowercase(vi).contains("âm lượng"))
        assertTrue(LocalVoiceCommandRouter.normalizeVietnameseAsrTypos("mở gúc gồ mép").lowercase(vi).contains("google maps"))
        assertTrue(LocalVoiceCommandRouter.normalizeVietnameseAsrTypos("bật camera xung quanh").lowercase(vi).contains("cam 360"))

        // Terse commands while protecting map zoom
        assertTrue(LocalVoiceCommandRouter.normalizeVietnameseAsrTypos("bài sau").lowercase(vi).contains("bài tiếp theo"))
        assertTrue(LocalVoiceCommandRouter.normalizeVietnameseAsrTypos("to lên").lowercase(vi).contains("tăng âm lượng"))
        assertEquals("zoom to lên", LocalVoiceCommandRouter.normalizeVietnameseAsrTypos("zoom to lên").lowercase(vi))

        // Fuzz / overlong input safety cap
        val longIn = "a".repeat(1000)
        assertTrue(LocalVoiceCommandRouter.normalizeVietnameseAsrTypos(longIn).length <= 320)
    }

    @Test
    fun commandVerification_detectsFailuresAndPreservesHealthyReplies() {
        assertEquals("https://gemini.google.com/app/62156165b7813cfe", RuntimeHealthMonitor.GEMINI_BUG_REPORT_URL)

        // Các phản hồi lỗi phải bị bắt để báo về Gemini
        assertTrue(RuntimeHealthMonitor.isCommandFailureReply(""))
        assertTrue(RuntimeHealthMonitor.isCommandFailureReply("Dạ không mở được Vietmap Live trên đầu Android ạ."))
        assertTrue(RuntimeHealthMonitor.isCommandFailureReply("Em chưa cấp quyền Trợ năng nên chưa thể đóng ứng dụng."))
        assertTrue(RuntimeHealthMonitor.isCommandFailureReply("Đã gặp lỗi khi đọc cảm biến OBD2."))

        // Các phản hồi bình thường / báo xe không có lỗi không được báo nhầm
        assertFalse(RuntimeHealthMonitor.isCommandFailureReply("Dạ em đã tăng âm lượng lên 60 phần trăm ạ."))
        assertFalse(RuntimeHealthMonitor.isCommandFailureReply("Xe hoàn toàn bình thường, hiện không có lỗi OBD2 nào."))
        assertFalse(RuntimeHealthMonitor.isCommandFailureReply("Em đã mở Zing MP3 phát nhạc dưới nền ạ."))
    }
}
