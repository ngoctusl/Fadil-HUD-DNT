package com.fadil.obdhud.assistant

import com.fadil.obdhud.data.PrefsManager
import java.text.Normalizer
import java.util.Locale

/**
 * Bộ điều phối hội thoại thông minh trên xe (Voice Conversation Coordinator):
 * 1. Tò mò hỏi người lạ: khi phát hiện giọng lạ nói câu có nghĩa -> nhắc lại / tóm tắt tự nhiên câu vừa nói
 *    và hỏi Chủ xe cách gọi người đó.
 * 2. Phân quyền Chủ xe nghiêm ngặt: CHỈ giọng của Chủ xe (`isOwner = true`) mới được gán tên,
 *    xác nhận lưu tên hoặc yêu cầu bỏ qua. Fadil tự hỏi xác nhận lại cho đến khi Chủ xe gật đầu đúng tên.
 * 3. Hỗ trợ 2 chế độ nói chuyện:
 *    - `wakeWordOnlyMode = true`: chỉ trả lời khi gọi "Fadil" (vẫn giữ mạch hội thoại 15s sau khi vừa đáp).
 *    - `wakeWordOnlyMode = false`: rảnh tay nói và trả lời tự nhiên như 1 người ngồi cùng trên xe.
 */
class VoiceConversationCoordinator(
    private val prefs: PrefsManager,
    private val voiceprintStore: SpeakerVoiceprintStore,
    private val onSpeak: (text: String, queueAdd: Boolean) -> Unit,
    private val onUiUpdate: (header: String, body: String, durationMs: Long) -> Unit,
    private val onRouteToAssistant: (spokenText: String, speakerName: String?, isAutoTriggered: Boolean) -> Unit,
    private val isSelfEchoCheck: (String) -> Boolean = { false },
    private val isTtsSpeakingCheck: () -> Boolean = { false },
    private val onInterruptTts: () -> Unit = {}
) {

    private enum class NamingState {
        IDLE,
        AWAITING_NAME_FROM_OWNER,
        AWAITING_NAME_CONFIRMATION
    }

    private data class QueuedFollowUp(
        val cleanedText: String,
        val speakerLabel: String,
        val queuedAtMs: Long
    )

    private data class PendingStranger(
        val embedding: FloatArray,
        val dspEmbedding: FloatArray? = null,
        val pitchHz: Float,
        val quotedText: String,
        val createdMs: Long,
        val unnamedProfileId: String? = null
    )

    private val stateLock = Any()
    @Volatile private var namingState = NamingState.IDLE
    private var pendingStranger: PendingStranger? = null
    private var candidateName: String? = null
    @Volatile private var stateUpdatedMs = 0L
    private var lastStrangerAskMs = 0L
    private var lastNonOwnerReminderMs = 0L
    @Volatile private var lastAssistantReplyMs = 0L

    /** Mở cửa sổ lắng nghe nối tiếp ngay khi trợ lý vừa chủ động hỏi thăm để người lái đáp ngắn không cần gọi wake-word. */
    fun notifyProactiveAssistantSpoke() {
        lastAssistantReplyMs = System.currentTimeMillis()
    }
    @Volatile private var lastDispatchedUtteranceNorm: String = ""
    @Volatile private var lastDispatchedUtteranceMs: Long = 0L
    @Volatile private var lastBargeInMs = 0L
    @Volatile private var queuedFollowUp: QueuedFollowUp? = null
    private var lastUnclearAskMs = 0L

    private fun resolveOwnerLabel(owner: SpeakerVoiceprintStore.VoiceProfile? = voiceprintStore.getOwnerProfile()): String {
        return owner?.name?.trim()?.takeIf { it.isNotBlank() }
            ?: prefs.driverName.trim().ifBlank { "ông chủ" }
    }

    /**
     * Gia hạn cửa sổ hội thoại nối tiếp (25s) tính từ thời điểm Fadil VỪA ĐỌC XONG câu trả lời,
     * tránh trường hợp câu trả lời dài 15-20s làm hết thời gian nghe tiếp trước khi chủ xe kịp đáp.
     */
    fun notifyBargeInTriggered() {
        synchronized(stateLock) {
            val now = System.currentTimeMillis()
            lastBargeInMs = now
            // Mở ngay cửa sổ hội thoại nối tiếp 25s kể cả khi ngắt lời lúc chào mở khóa hoặc bài đọc dài > 60s
            lastAssistantReplyMs = now
        }
    }

    fun notifyAssistantSpeechEnded() {
        synchronized(stateLock) {
            val now = System.currentTimeMillis()
            if (lastAssistantReplyMs > 0L && (now - lastAssistantReplyMs) <= 120_000L) {
                lastAssistantReplyMs = now
            }
        }
    }

    /**
     * Lấy ra câu hỏi có nghĩa đã được nghe ngầm & xếp hàng trong lúc Fadil đang đọc dở câu trước,
     * để nối tiếp trả lời mượt mà ngay sau khi câu trước kết thúc.
     */
    fun consumeQueuedFollowUp(): Pair<String, String>? {
        synchronized(stateLock) {
            val q = queuedFollowUp ?: return null
            queuedFollowUp = null
            val now = System.currentTimeMillis()
            if (now - q.queuedAtMs > QUEUED_FOLLOW_UP_TTL_MS) return null
            lastAssistantReplyMs = now
            return q.cleanedText to q.speakerLabel
        }
    }

    fun clearQueuedFollowUp() {
        synchronized(stateLock) {
            queuedFollowUp = null
        }
    }

    /**
     * Chủ động hỏi lại một cách tự nhiên khi mic bắt được tiếng người nhưng bị lẫn ồn/nghe chưa rõ
     * (chỉ kích hoạt khi đang trong mạch trò chuyện 25s hoặc đang chờ đặt tên để không làm phiền khi im lặng).
     */
    fun onUnclearUtterance(rawFragment: String, voicedFrames: Int) {
        synchronized(stateLock) {
            // Không bao giờ hỏi lại vớ vẩn khi TTS đang nói hoặc khi chỉ là tiếng ồn cabin bình thường
            if (isTtsSpeakingCheck()) return
            val now = System.currentTimeMillis()
            val waitingOwnerNaming = namingState != NamingState.IDLE
            if (!waitingOwnerNaming) return
            if (now - lastUnclearAskMs < UNCLEAR_ASK_COOLDOWN_MS) return
            if (voicedFrames < 10 && rawFragment.isBlank()) return
            askToRepeatNaturally(resolveOwnerLabel(), now)
        }
    }

    private fun askToRepeatNaturally(who: String, now: Long) {
        lastUnclearAskMs = now
        lastAssistantReplyMs = now
        val target = who.ifBlank { "ông chủ" }
        val reply = listOf(
            "Ơ vừa rồi hơi lẫn tiếng ồn nên em chưa nghe rõ, $target nói lại giúp em nhé!",
            "Dạ đoạn vừa rồi em bắt chưa kịp, $target nhắc lại gọn giúp em một câu nhé!",
            "À em nghe hơi nhỏ chưa rõ ý của $target, $target nói lại giúp em với!"
        ).random()
        onUiUpdate("🎙️ Chưa nghe rõ", reply, 5_500L)
        onSpeak(reply, false)
    }

    private fun isRepeatedNoiseLoop(words: List<String>): Boolean {
        if (words.size >= 3 && words.toSet().size == 1) return true
        var run = 1
        for (i in 1 until words.size) {
            if (words[i] == words[i - 1]) {
                run++
                if (run >= 3) return true
            } else {
                run = 1
            }
        }
        if (words.size >= 6 && words.toSet().size <= 2) return true
        return false
    }

    private fun isAsrHallucinationOrNoiseLoop(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return true
        val low = t.lowercase(Locale("vi", "VN"))
        if ((low.startsWith("[") && low.endsWith("]")) || (low.startsWith("(") && low.endsWith(")"))) return true
        if (ASR_OFFLINE_HALLUCINATIONS.any { low.contains(it) }) return true
        val folded = foldVi(t)
        val words = folded.split(REGEX_WHITESPACE).filter { it.isNotBlank() }
        if (words.isEmpty()) return true
        if (isRepeatedNoiseLoop(words)) return true
        if (words.size >= 3 && words.all { it.length <= 2 }) {
            val meaningfulTwo = setOf("mo", "ve", "di", "ra", "to", "vo", "do", "xe", "lo")
            if (words.none { it in meaningfulTwo }) return true
        }
        return false
    }

    private fun isGarbledFragment(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return true
        if (isAsrHallucinationOrNoiseLoop(t)) return true
        val folded = foldVi(t)
        val okShort = setOf("co", "khong", "u", "ok", "da", "vang", "di", "ke", "bat", "tat", "thoi", "dung", "tiep", "lai", "hat", "tho")
        if (folded in okShort) return false
        val words = folded.split(REGEX_WHITESPACE).filter { it.isNotBlank() }
        return words.size == 1 && folded.length <= 2
    }

    /**
     * @return true nếu câu nói đã được xử lý/hiển thị thẻ phản hồi; false nếu bỏ qua im lặng (tự vọng hoặc tiếng nói nền).
     */
    fun onUnifiedUtterance(
        spokenRaw: String,
        sample: SpeakerVoiceprintEngine.VoiceprintSample,
        match: SpeakerVoiceprintStore.MatchResult,
        isMusicPlaying: Boolean = false,
        capturedDuringTts: Boolean = false
    ): Boolean {
        val spoken = spokenRaw.trim()
        if (spoken.length < 2) {
            recordDrop("Câu quá ngắn (<2 ký tự)", spoken)
            return false
        }
        // Chặn tuyệt đối giọng vang lại từ chính loa TTS của Fadil
        if (isSelfEchoCheck(spoken)) {
            recordDrop("Tự vọng loa TTS", spoken)
            return false
        }
        // Chế độ Lab Test: Bỏ qua toàn bộ cổng chặn (nghe được là xử lý ngay, chỉ giữ chống tự vọng TTS)
        if (prefs.labBypassVoiceGates) {
            val nowBypass = System.currentTimeMillis()
            val ownerName = voiceprintStore.getOwnerProfile()?.name?.takeIf { it.isNotBlank() } ?: prefs.driverName.ifBlank { "ông chủ" }
            if (isTtsSpeakingCheck()) onInterruptTts()
            lastAssistantReplyMs = nowBypass
            onUiUpdate("⚡ Đã nghe $ownerName (Bypass)", "“$spoken”", 3_500L)
            onRouteToAssistant(spoken, ownerName, false)
            return true
        }
        // v3.55.32: Chặn ảo giác phụ đề nhạc/YouTube và chuỗi lặp nhiễu do mic kém / rè / gió
        if (isAsrHallucinationOrNoiseLoop(spoken)) {
            recordDrop("Lọc nhiễu/lặp/ảo giác ASR", spoken)
            return false
        }
        // Tùy chọn người dùng: tắt trả lời khi xe đang bật nhạc
        if (isMusicPlaying && !prefs.replyWhileMusicPlayingEnabled) {
            recordDrop("Đang tắt trả lời khi phát nhạc", spoken)
            return false
        }
        val now = System.currentTimeMillis()

        // Tự hủy phiên hỏi tên nếu quá 50 giây không ai phản hồi
        val activeNaming = synchronized(stateLock) {
            if (namingState != NamingState.IDLE && now - stateUpdatedMs > NAMING_TIMEOUT_MS) {
                namingState = NamingState.IDLE
                pendingStranger = null
                candidateName = null
                stateUpdatedMs = 0L
            }
            namingState != NamingState.IDLE && pendingStranger != null
        }

        val profile = match.profile
        val owner = voiceprintStore.getOwnerProfile()
        val ownerLabel = resolveOwnerLabel(owner)

        // 1. Đang trong phiên chờ Chủ xe đặt tên người lạ (nếu người dùng chuyển sang nói chuyện khác -> tự thoát và trả lời bình thường)
        if (activeNaming) {
            val handled = handleOwnerNamingTurn(spoken, sample, profile, ownerLabel, now)
            if (handled) return true
        }

        // 2. Phát hiện giọng LẠ (chưa khớp ai hoặc chưa đặt tên)
        // v3.55.23: Chuẩn hóa lỗi ASR cabin ồn trước khi kiểm tra lệnh điều khiển trong lúc có nhạc,
        // và hạ ngưỡng voiceprint khi nhạc đã chủ động duck nhỏ (PTT / đang đối thoại) để không tự drop giọng chủ xe.
        val normalizedSpoken = LocalVoiceCommandRouter.normalizeVietnameseAsrTypos(spoken)
        // v3.55.28: Chống trẻ nhỏ nghịch ngợm ở hàng ghế sau la hét tắt màn hình / đóng ứng dụng đang dẫn đường
        // (chỉ chặn khi giọng cao trẻ em >= 275Hz, không khớp chủ xe < 0.22 và không gọi tên trợ lý)
        val normLowForSafety = normalizedSpoken.lowercase(Locale("vi", "VN"))
        val isDestructiveCmd = listOf("tắt màn hình", "đóng ứng dụng", "tắt ứng dụng", "đóng app", "tắt app", "thoát app", "thoát ứng dụng", "đóng vietmap", "tắt vietmap", "đóng bản đồ", "tắt bản đồ", "đóng cái bản đồ", "tắt cái bản đồ", "tắt cái màn hình", "tắt cam 360", "đóng cam 360", "hủy dẫn đường", "dừng dẫn đường", "xóa nhắc", "cứu hộ", "sos").any { normLowForSafety.contains(it) }
        val isChildHighPitchDestructive = owner != null &&
            isDestructiveCmd &&
            !containsWakeWord(spoken) &&
            sample.pitchHz >= 275f &&
            match.ownerScore < (if (sample.isNeural) 0.22f else 0.36f)
        if (isChildHighPitchDestructive) {
            recordDrop("Giọng cao trẻ em + lệnh nhạy cảm", spoken)
            return false
        }
        val musicDuckedNow = com.fadil.obdhud.alert.SmoothMusicDuckController.isCurrentlyDucked
        val inMusicFollowUp = (now - lastAssistantReplyMs) <= 20_000L
        val ownerShiftThresh = when {
            !isMusicPlaying -> if (sample.isNeural) 0.24f else 0.42f
            musicDuckedNow -> if (sample.isNeural) 0.26f else 0.44f
            else -> if (sample.isNeural) 0.36f else 0.50f
        }
        // Chặn tuyệt đối ngay từ cửa nếu mẫu giọng khớp nằm trong danh sách BỎ QUA (allowReply = false)
        // — áp dụng cho cả giọng đã đặt tên lẫn giọng chưa đặt tên, không hỏi lại người lạ và không nhận nhầm sang Chủ xe!
        if (profile != null && !profile.allowReply) {
            recordDrop("Đã bỏ qua mẫu giọng (${profile.name})", spoken)
            return false
        }

        val isUnextractedSoftVoice = sample.pitchHz <= 0f && sample.embedding.all { it == 0f }
        val likelyOwnerVoiceShift = owner != null &&
            (profile == null || !profile.isNamed) &&
            (match.ownerScore >= ownerShiftThresh || (!isMusicPlaying && isUnextractedSoftVoice && isMeaningfulSentence(spoken)))
        val effectiveProfile = if (likelyOwnerVoiceShift) owner else profile

        // Cập nhật mẫu thoại chữ & clip nghe lại SAU khi đã loại tự vọng TTS
        effectiveProfile?.let { matchedProfile ->
            voiceprintStore.updateProfileSampleMedia(
                id = matchedProfile.id,
                transcript = spoken,
                pcm = sample.previewPcm
            )
        }

        val isUnknownOrUnnamed = effectiveProfile == null || !effectiveProfile.isNamed
        if (isUnknownOrUnnamed) {
            // Khi đang phát nhạc xe: KHÔNG lưu giọng ca sĩ làm "Giọng nói #N" và KHÔNG bật hỏi người lạ;
            // CHỈ cho qua nếu gọi tên xe, đang trong mạch hội thoại 25s, hoặc là lệnh điều khiển xe/nhạc trực tiếp!
            if (isMusicPlaying) {
                val directMusicOverride = containsWakeWord(spoken) ||
                    isDirectCarOrMediaCommand(normalizedSpoken, strictForMusic = true) ||
                    (musicDuckedNow && isMeaningfulSentence(spoken)) ||
                    (inMusicFollowUp && isMeaningfulSentence(spoken) &&
                        (owner == null || match.ownerScore >= (if (sample.isNeural) 0.26f else 0.44f)))
                if (!directMusicOverride) {
                    recordDrop("Đang có nhạc + chưa khớp chủ xe/chưa gọi tên", spoken)
                    return false
                }
            }
            // Lưu ngay giọng lạ kèm đoạn thoại chữ dài + ghi âm ngắn để Chủ xe luôn có thể vào Cài đặt nghe lại & xác nhận tên
            val recordedUnnamed = if (!isMusicPlaying && effectiveProfile == null && !likelyOwnerVoiceShift && isMeaningfulSentence(spoken)) {
                voiceprintStore.recordPendingUnnamedVoice(
                    embedding = sample.embedding,
                    pitchHz = sample.pitchHz,
                    transcript = spoken,
                    pcm = sample.previewPcm
                )
            } else null
            val unnamedIdForPending = recordedUnnamed?.id ?: effectiveProfile?.takeIf { !it.isNamed }?.id
            // Chỉ hỏi người lạ khi thực sự khác hẳn giọng chủ xe (ownerScore < 0.20f); tránh cắt ngang chủ xe lúc đang di chuyển ồn đường!
            val clearlyNotOwner = match.ownerScore < (if (sample.isNeural) 0.20f else 0.36f)
            // v3.55.27: Không bao giờ hỏi đặt tên người lạ khi câu nói gọi tên trợ lý hoặc là lệnh điều khiển xe/nhạc trực tiếp
            // (tránh nhận nhầm chủ xe lúc đang ốm/khàn giọng làm người lạ và cắt ngang lệnh!)
            if (!isMusicPlaying && prefs.curiousStrangerNamingEnabled &&
                owner != null &&
                !likelyOwnerVoiceShift &&
                clearlyNotOwner &&
                !containsWakeWord(spoken) && !isDirectCarOrMediaCommand(normalizedSpoken) &&
                now - lastStrangerAskMs >= STRANGER_ASK_COOLDOWN_MS &&
                isMeaningfulSentence(spoken)
            ) {
                synchronized(stateLock) {
                    pendingStranger = PendingStranger(
                        embedding = sample.embedding.copyOf(),
                        dspEmbedding = sample.dspEmbedding?.copyOf(),
                        pitchHz = sample.pitchHz,
                        quotedText = spoken,
                        createdMs = now,
                        unnamedProfileId = unnamedIdForPending
                    )
                    candidateName = null
                    namingState = NamingState.AWAITING_NAME_FROM_OWNER
                    stateUpdatedMs = now
                    lastStrangerAskMs = now
                }

                val quotedSummary = summarizeNaturally(spoken)
                val ask = "Ơ, ai vừa nói “$quotedSummary” thế $ownerLabel? Nếu là giọng $ownerLabel thì bảo “giọng tôi” để em học thêm, còn không cứ nói tên hoặc “thôi” nhé!"
                onUiUpdate("🤔 Fadil hỏi nhanh", ask, 9_500L)
                onSpeak(ask, false)
                lastAssistantReplyMs = now
                return true
            }

            // Nếu bật "Chỉ trả lời giọng đã đặt tên" -> chỉ lọc câu nói nền, vẫn LUÔN trả lời nếu gọi tên xe hoặc đang trò chuyện
            val directCallOrFollowUp = containsWakeWord(spoken) || (now - lastAssistantReplyMs) <= FOLLOW_UP_WINDOW_MS
            if (prefs.onlyReplyNamedVoices && voiceprintStore.hasAnyNamedProfile() && !directCallOrFollowUp) {
                recordDrop("Chỉ trả lời giọng đã đặt tên (lệch vân giọng)", spoken)
                return false
            }
        }

        // 3. Kiểm tra quyền trả lời của hồ sơ giọng nói này
        if (effectiveProfile != null && !effectiveProfile.allowReply) {
            recordDrop("Hồ sơ giọng đang tắt quyền trả lời", spoken)
            return false
        }

        // 4. Chế độ chỉ trả lời khi gọi tên vs Rảnh tay tự nhiên (hỗ trợ khớp phát âm mờ & bỏ dấu Tiếng Việt)
        var cleanedText = spoken
        val inFollowUpWindow = (now - lastAssistantReplyMs) <= FOLLOW_UP_WINDOW_MS
        val hasWake = containsWakeWord(spoken)

        // Khi loa OXPRO đang phát nhạc/YouTube/Radio: CHẶN TUYỆT ĐỐI lời bài hát & tiếng nhân vật từ loa
        // (kể cả khi giọng ca sĩ na ná giọng chủ xe) — chỉ cho qua nếu gọi rõ tên trợ lý ("Fadil ơi"...),
        // nói lệnh điều khiển xe/nhạc trực tiếp ("tắt nhạc", "qua bài", "tăng âm lượng"...), hoặc đang nối tiếp trong 10s!
        if (isMusicPlaying) {
            val verifiedOwnerThresh = if (musicDuckedNow) {
                if (sample.isNeural) 0.28f else 0.44f
            } else {
                if (sample.isNeural) 0.42f else 0.54f
            }
            val isVerifiedOwnerVoice = (effectiveProfile?.isOwner == true) &&
                !isUnextractedSoftVoice &&
                match.ownerScore >= verifiedOwnerThresh
            val inStrictMusicFollowUp = inMusicFollowUp &&
                ((effectiveProfile?.isOwner == true && !isUnextractedSoftVoice &&
                    match.ownerScore >= (if (musicDuckedNow) (if (sample.isNeural) 0.26f else 0.44f) else (if (sample.isNeural) 0.34f else 0.48f))) ||
                    (owner == null && musicDuckedNow))
            val ownerDuckedShortCmd = musicDuckedNow &&
                (isVerifiedOwnerVoice || owner == null) &&
                isMeaningfulSentence(spoken) &&
                spoken.trim().split(REGEX_WHITESPACE).size <= 14
            if (!hasWake && !isDirectCarOrMediaCommand(normalizedSpoken, strictForMusic = true) && !inStrictMusicFollowUp && !ownerDuckedShortCmd) {
                recordDrop("Đang có nhạc + không phải lệnh xe/nhạc cứng", spoken)
                return false
            }
        }

        if (prefs.wakeWordOnlyMode && !hasWake && !inFollowUpWindow) {
            recordDrop("Chế độ chỉ nghe khi gọi tên (Wake-Word)", spoken)
            return false
        }

        if (hasWake) {
            cleanedText = stripWakeWord(spoken)
            if (cleanedText.isBlank()) {
                val who = effectiveProfile?.takeIf { it.isNamed }?.name?.trim()?.takeIf { it.isNotBlank() } ?: ownerLabel
                val folded = foldVi(spoken)
                val ack = when {
                    folded.contains("con vo") || folded.contains("vo oi") -> listOf(
                        "Dạ, con vợ nghe đây $who ơi, có chuyện gì thế ạ?",
                        "Ới $who, vợ hai nghe rõ rồi đây, bảo em đi!",
                        "Có em đây $who ơi, cần em giúp gì nào?"
                    ).random()
                    folded.contains("vo hai") -> listOf(
                        "Dạ, vợ hai nghe đây $who ơi!",
                        "Em nghe rõ rồi $who ơi, $who nói đi ạ!"
                    ).random()
                    else -> listOf(
                        "Dạ, em nghe đây $who ơi!",
                        "Có em đây $who, cần gì cứ bảo em nhé!",
                        "Dạ $who gọi em ạ, em đang nghe đây!"
                    ).random()
                }
                onUiUpdate("🎙️ Fadil đang nghe", ack, 5_500L)
                onSpeak(ack, false)
                lastAssistantReplyMs = now
                return true
            }
        }

        val speakerName = effectiveProfile?.takeIf { it.isNamed }?.name
        val heardLabel = speakerName ?: ownerLabel
        val ttsActiveNow = capturedDuringTts || isTtsSpeakingCheck()

        // === XỬ LÝ THÔNG MINH KHI FADIL ĐANG ĐỌC DỞ CÂU TRẢ LỜI ===
        // 1. Lệnh dừng hẳn ("Thôi", "Dừng lại", "Đủ rồi", "Im đi") -> ngắt TTS ngay lập tức
        if (isStopAssistantPhrase(cleanedText) && (ttsActiveNow || (now - lastBargeInMs) <= 8_000L || inFollowUpWindow)) {
            if (ttsActiveNow) onInterruptTts()
            clearQueuedFollowUp()
            lastAssistantReplyMs = 0L
            lastBargeInMs = 0L
            onUiUpdate("🤫 Đã dừng đọc", "Dạ em dừng rồi ạ.", 2_000L)
            return true
        }

        if (ttsActiveNow) {
            // 2. Câu quan trọng / thay đổi ý trả lời / lệnh điều khiển xe trực tiếp -> ngắt TTS và xử lý ngay!
            if (isUrgentOrIntentChangingCommand(spoken, cleanedText, hasWake)) {
                onInterruptTts()
                clearQueuedFollowUp()
                lastAssistantReplyMs = now
                onUiUpdate("🗣️ Đã nghe $heardLabel", "“$cleanedText”", 3_500L)
                onRouteToAssistant(cleanedText, heardLabel, false)
                return true
            }
            // 3. Câu hỏi có nghĩa bình thường -> KHÔNG cắt ngang câu đang đọc; xếp hàng để trả lời nối tiếp ngay sau khi đọc xong!
            if (isMeaningfulFollowUpDuringTts(cleanedText)) {
                synchronized(stateLock) {
                    queuedFollowUp = QueuedFollowUp(
                        cleanedText = cleanedText,
                        speakerLabel = heardLabel,
                        queuedAtMs = now
                    )
                    lastAssistantReplyMs = now
                }
                return true
            }
            // 4. Tiếng ồn / từ đệm ngắn / âm rác hiểu nhầm trong lúc đang đọc -> BỎ QUA HOÀN TOÀN!
            recordDrop("Đang đọc TTS + câu ngắn không phải lệnh ngắt", spoken)
            return false
        }

        // === XỬ LÝ KHI KHÔNG ĐANG PHÁT TTS ===
        // Lọc bỏ triệt để tiếng ồn/từ đệm vô nghĩa (chỉ hỏi lại nếu chủ xe chủ động gọi rõ tên xe mà phần sau bị nhiễu)
        if (!hasWake && isNoiseOrMeaninglessFragment(cleanedText)) {
            recordDrop("Tiếng ồn/từ đệm ngắn không có từ khóa", spoken)
            return false
        }
        val isRecognizedOwnerOrSingleDriver = (effectiveProfile?.isOwner == true) || (owner == null)
        if (hasWake && isGarbledFragment(cleanedText) && (now - lastUnclearAskMs) >= UNCLEAR_ASK_COOLDOWN_MS) {
            askToRepeatNaturally(heardLabel, now)
            return true
        }
        val allowOpenHandsFree = !prefs.wakeWordOnlyMode && isMeaningfulSentence(cleanedText) &&
            (isRecognizedOwnerOrSingleDriver || !prefs.onlyReplyNamedVoices || effectiveProfile?.isNamed == true)
        if (!hasWake && !inFollowUpWindow && !allowOpenHandsFree && isGarbledFragment(cleanedText)) {
            recordDrop("Câu bị vỡ chữ/nhiễu (garbled)", spoken)
            return false
        }
        val dispatchNorm = foldVi(cleanedText)
        if (dispatchNorm.isNotBlank() && dispatchNorm == lastDispatchedUtteranceNorm && (now - lastDispatchedUtteranceMs) < 2_200L) {
            recordDrop("Trùng câu vừa xử lý (<2.2s)", spoken)
            return false
        }
        lastDispatchedUtteranceNorm = dispatchNorm
        lastDispatchedUtteranceMs = now
        lastAssistantReplyMs = now
        onUiUpdate("🗣️ Đã nghe $heardLabel", "“$cleanedText”", 3_500L)
        val treatAsAutoAmbient = !prefs.wakeWordOnlyMode && !hasWake && !inFollowUpWindow && !allowOpenHandsFree
        onRouteToAssistant(cleanedText, heardLabel, treatAsAutoAmbient)
        return true
    }

    private fun handleOwnerNamingTurn(
        spoken: String,
        currentSample: SpeakerVoiceprintEngine.VoiceprintSample,
        speaker: SpeakerVoiceprintStore.VoiceProfile?,
        ownerLabel: String,
        now: Long
    ): Boolean {
        val pending = pendingStranger ?: run {
            resetNamingState()
            return false
        }

        val low = spoken.lowercase(Locale("vi", "VN")).trim()

        // 1) Chủ xe xác nhận đó là giọng của chính mình (hoạt động KỂ CẢ khi CAM++ chưa khớp chủ xe do ồn/xa mic!)
        if (isSelfOwnerClaim(low)) {
            // Xóa ngay hồ sơ tạm "Giọng nói #N" vừa tạo nhầm cho câu nói này để không tranh chấp với Chủ xe về sau!
            pending.unnamedProfileId?.takeIf { it.isNotBlank() }?.let { dupId ->
                voiceprintStore.deleteProfile(dupId)
            }
            val samplesToLearn = buildList {
                if (pending.embedding.size >= 16 && pending.embedding.any { it != 0f }) {
                    add(pending.embedding)
                }
                pending.dspEmbedding?.takeIf { it.size >= 16 && it.any { v -> v != 0f } }?.let { add(it) }
                if (currentSample.embedding.size >= 16 && currentSample.embedding.any { it != 0f }) {
                    add(currentSample.embedding)
                }
                currentSample.dspEmbedding?.takeIf { it.size >= 16 && it.any { v -> v != 0f } }?.let { add(it) }
            }
            if (samplesToLearn.isNotEmpty()) {
                voiceprintStore.enrollNamedProfile(
                    name = ownerLabel,
                    embeddings = samplesToLearn,
                    pitchHz = pending.pitchHz.takeIf { it > 40f } ?: currentSample.pitchHz,
                    makeOwner = true
                )
            }
            val originalUtterance = pending.quotedText.trim()
            resetNamingState()
            lastStrangerAskMs = now
            lastAssistantReplyMs = now
            if (isMeaningfulSentence(originalUtterance)) {
                onUiUpdate("👑 Đã học thêm giọng $ownerLabel", "Đang trả lời: “$originalUtterance”", 4_500L)
                onRouteToAssistant(originalUtterance, ownerLabel, false)
            } else {
                val msg = "À hóa ra là giọng $ownerLabel ạ, em xin lỗi nhận nhầm nhé! Em vừa học thêm mẫu giọng này của $ownerLabel rồi, lần sau không hỏi lại nữa đâu ạ!"
                onUiUpdate("👑 Đã học thêm giọng $ownerLabel", msg, 6_500L)
                onSpeak(msg, false)
            }
            return true
        }

        // 2) Bỏ qua / phim / tivi / thôi -> xóa hồ sơ tạm "Giọng nói #N" (nếu có) và thoát ngay lập tức
        if (isSkipPhrase(low)) {
            pending.unnamedProfileId?.takeIf { it.isNotBlank() }?.let { dupId ->
                voiceprintStore.deleteProfile(dupId)
            }
            resetNamingState()
            lastStrangerAskMs = now
            val msg = "Dạ vâng, em bỏ qua luôn ạ!"
            onUiUpdate("👌 Đã bỏ qua", msg, 3_500L)
            onSpeak(msg, false)
            lastAssistantReplyMs = now
            return true
        }

        // 3) Nếu người dùng gọi xe hoặc nói sang câu chuyện khác -> âm thầm hủy hỏi tên để trợ lý trả lời bình thường
        if (containsWakeWord(spoken) || isUnrelatedConversation(low)) {
            resetNamingState()
            return false
        }

        // 4) Trích tên ngắn gọn và LƯU THẲNG 1 BƯỚC (không bắt xác nhận vòng vo 2 lần nữa)
        val hasExplicitNamingCue = hasExplicitNamePrefix(low)
        val isOwnerOrExplicit = (speaker?.isOwner == true) || hasExplicitNamingCue
        val extracted = extractSpokenName(spoken)
        if (isOwnerOrExplicit && !extracted.isNullOrBlank()) {
            // Xóa bản ghi tạm "Giọng nói #N" trước khi lưu hồ sơ chính thức có tên để không bị trùng hồ sơ
            pending.unnamedProfileId?.takeIf { it.isNotBlank() }?.let { dupId ->
                voiceprintStore.deleteProfile(dupId)
            }
            val strangerVecs = buildList {
                if (pending.embedding.size >= 16 && pending.embedding.any { it != 0f }) add(pending.embedding)
                pending.dspEmbedding?.takeIf { it.size >= 16 && it.any { v -> v != 0f } }?.let { add(it) }
            }
            voiceprintStore.enrollNamedProfile(
                name = extracted,
                embeddings = strangerVecs.ifEmpty { listOf(pending.embedding) },
                pitchHz = pending.pitchHz,
                makeOwner = false
            )
            resetNamingState()
            lastStrangerAskMs = now
            val doneMsg = "Dạ em nhớ giọng $extracted rồi nha!"
            onUiUpdate("✅ Đã lưu giọng: $extracted", doneMsg, 5_500L)
            onSpeak(doneMsg, false)
            lastAssistantReplyMs = now
            return true
        }

        // Không rõ hoặc không phải câu đặt tên -> âm thầm thoát luôn để không bám dai gây khó chịu
        resetNamingState()
        return false
    }

    fun resetNamingState() {
        synchronized(stateLock) {
            namingState = NamingState.IDLE
            pendingStranger = null
            candidateName = null
            stateUpdatedMs = 0L
        }
    }

    /**
     * Xác định câu nói trong lúc TTS đang trả lời có phải lệnh quan trọng / thay đổi ý trả lời
     * cần ngắt giọng ngay lập tức hay không.
     */
    private fun isUrgentOrIntentChangingCommand(rawSpoken: String, cleaned: String, hasWake: Boolean): Boolean {
        val f = foldVi(cleaned)
        if (f.isBlank()) return false
        if (isStopAssistantPhrase(cleaned)) return true
        // Các cụm từ chuyển hướng / sửa ý / dừng gấp
        if (INTENT_CHANGE_PHRASES.any { f.contains(it) }) return true
        // Lệnh điều khiển xe, nhạc, dẫn đường, âm lượng, gọi điện trực tiếp
        if (isDirectCarOrMediaCommand(rawSpoken) || isDirectCarOrMediaCommand(cleaned)) return true
        // Chủ động gọi tên xe + kèm một câu yêu cầu mới có nghĩa (VD: "Fadil ơi, đổi sang...")
        if (hasWake && isMeaningfulFollowUpDuringTts(cleaned)) return true
        return false
    }

    /**
     * Kiểm tra câu nói nghe ngầm trong lúc TTS đang nói có thực sự có nghĩa để xếp hàng trả lời nối tiếp hay không.
     * Lọc gắt tiếng ồn cabin, âm vọng ngắn và từ đệm vớ vẩn.
     */
    private fun isMeaningfulFollowUpDuringTts(text: String): Boolean {
        if (isNoiseOrMeaninglessFragment(text)) return false
        val folded = foldVi(text)
        val words = folded.split(REGEX_WHITESPACE).filter { it.isNotBlank() }
        if (words.size >= 3 && folded.length >= 9) {
            val meaningfulWords = words.count { it !in NOISE_ONLY_FILLERS }
            return meaningfulWords >= 2
        }
        if (words.size == 2 && folded.length >= 6) {
            return FOLLOW_UP_QUESTION_HINTS.any { folded.contains(it) }
        }
        return false
    }

    private fun isNoiseOrMeaninglessFragment(text: String): Boolean {
        val t = text.trim()
        if (t.length < 2) return true
        val folded = foldVi(t)
        if (folded.isBlank()) return true
        val words = folded.split(REGEX_WHITESPACE).filter { it.isNotBlank() }
        if (words.isEmpty()) return true
        if (words.all { it in NOISE_ONLY_FILLERS }) return true
        if (words.size == 1 && folded.length <= 3 && folded !in SHORT_VALID_SINGLE_WORDS) return true
        return false
    }

    private fun isStopAssistantPhrase(text: String): Boolean {
        val f = foldVi(text)
        if (f.isBlank()) return false
        return f in STOP_ASSISTANT_PHRASES
    }

    private fun isDirectCarOrMediaCommand(text: String, strictForMusic: Boolean = false): Boolean {
        val f = foldVi(text)
        if (f.isBlank()) return false
        val words = f.split(REGEX_WHITESPACE).filter { it.isNotBlank() }
        if (strictForMusic) {
            // Cho phép tối đa 12 từ cho các lệnh hành động rõ ràng (mở youtube bài..., chỉ đường đến..., gọi cho..., tăng độ sáng...)
            // vẫn chặn lời bài hát dài lê thê & các cụm trùng lời nhạc Việt sau khi bỏ dấu!
            if (words.size > 12) return false
            val padded = " $f "
            // v3.55.33: Chặn tuyệt đối lời bài hát, tin tức VTV, phim, quảng cáo và chuyện phiếm hành khách lọt vào mic khi đang mở nhạc
            if (MEDIA_BLEED_BLOCKERS.any { b -> padded.contains(" $b ") }) return false
            if (STRICT_MUSIC_COMMANDS.any { cmd -> padded.contains(" $cmd ") }) return true
            if (words.size in 2..12 && STRICT_MUSIC_ACTION_PREFIXES.any { p -> f.startsWith("$p ") }) {
                return STRICT_MUSIC_TARGETS.any { t -> padded.contains(" $t ") }
            }
            return false
        }
        return listOf(
            "tat nhac", "dung nhac", "tam dung", "ngung nhac", "bai tiep", "chuyen bai", "qua bai", "bai truoc",
            "nho tieng", "giam am luong", "to len", "tang am luong", "im lang", "tat tieng",
            "mo nhac", "bat nhac", "zing", "youtube", "vietmap", "chi duong", "dan duong",
            "cam 360", "camera 360", "tat cam", "mo cam", "man hinh chinh", "trang chu", "ve home", "doi bai", "bai khac", "dong ung dung", "tat app",
            "toc do", "nhiet do", "nuoc lam mat", "ac quy", "bao nhieu xang", "may gio", "ngay may", "thu may",
            "thoi tiet", "dang o dau", "ap suat lop", "cua xe", "dong ung dung", "dong toan bo"
        ).any { f.contains(it) }
    }

    private fun isMeaningfulSentence(text: String): Boolean {
        val trimmed = text.trim()
        val words = trimmed.split(REGEX_WHITESPACE).filter { it.isNotBlank() }
        return words.size >= 2 && trimmed.length >= 4
    }

    private fun summarizeNaturally(text: String): String {
        val clean = text.trim().replace(REGEX_WHITESPACE, " ")
        val words = clean.split(" ")
        if (words.size <= 12) return clean
        return words.take(11).joinToString(" ") + "..."
    }

    private fun expandedWakeAliases(): List<String> {
        val result = LinkedHashSet<String>()
        for (raw in prefs.getActiveWakeWords()) {
            val f = foldVi(raw)
            if (f.isBlank()) continue
            result.add(f)
            if (f.contains("fadil") || f.contains("pha diu")) {
                result.addAll(listOf("fadil", "pha diu", "pha dieu", "pha din", "pha di", "fa diu", "fa dil", "pha deu", "va diu", "ba diu", "fa dieu", "vinfast"))
            }
            if (f.contains("con vo") || f.contains("vo hai")) {
                result.addAll(listOf("con vo", "vo hai", "vo oi", "em vo"))
            }
            if (f.contains("xe oi")) {
                result.addAll(listOf("xe oi", "o to oi"))
            }
            if (f.contains("tro ly")) {
                result.addAll(listOf("tro ly", "em oi", "alo em"))
            }
        }
        return result.sortedByDescending { it.length }
    }

    private fun containsWakeWord(text: String): Boolean {
        val folded = foldVi(text)
        if (folded.isBlank()) return false
        val padded = " $folded "
        return expandedWakeAliases().any { alias ->
            alias.isNotBlank() && padded.contains(" $alias ")
        }
    }

    private fun stripWakeWord(text: String): String {
        var out = text.trim()
        val rawWords = prefs.getActiveWakeWords().sortedByDescending { it.length }
        for (w in rawWords) {
            if (w.isBlank()) continue
            out = out.replace(Regex("(?i)" + Regex.escape(w)), " ")
        }
        // Xóa thêm các biến thể phát âm ASR của từ gọi ở đầu/cuối câu
        for (rgx in PHONETIC_WAKE_REGEXES) {
            out = out.replace(rgx, " ")
        }
        out = out.replace(REGEX_LEADING_PUNCT, "")
            .replace(REGEX_LEADING_GREETING, "")
            .replace(REGEX_TRAILING_PARTICLE, "")
            .replace(REGEX_WHITESPACE, " ")
            .trim()
        return out
    }

    private fun foldVi(input: String): String {
        val lower = input.lowercase(Locale.ROOT).replace('đ', 'd')
        val decomposed = Normalizer.normalize(lower, Normalizer.Form.NFD)
        return decomposed
            .replace(REGEX_DIACRITICS, "")
            .replace(REGEX_NON_ALNUM_SPACE, " ")
            .replace(REGEX_WHITESPACE, " ")
            .trim()
    }

    private fun isSelfOwnerClaim(low: String): Boolean {
        val f = foldVi(low)
        return listOf(
            "giong toi", "la toi", "toi day", "toi ma", "cua toi", "chinh toi", "toi chu ai",
            "giong anh", "la anh", "anh day", "anh ma", "cua anh", "chinh anh", "anh chu ai",
            "giong tao", "la tao", "tao day", "tao ma", "cua tao", "tao chu ai",
            "giong minh", "la minh", "minh day", "cua minh",
            "giong to", "la to", "cua to",
            "chu xe", "giong chu", "nguoi lai"
        ).any { f == it || f.contains(it) }
    }

    private fun isSkipPhrase(low: String): Boolean {
        val f = foldVi(low)
        return listOf(
            "bo qua", "thoi", "khong can", "dung luu", "khong luu", "dung hoi",
            "huy", "ke di", "ke no", "khach la", "phim", "ti vi", "tivi", "dien thoai", "loa", "nhac", "youtube"
        ).any { f.contains(it) }
    }

    private fun hasExplicitNamePrefix(low: String): Boolean {
        val f = foldVi(low)
        return listOf(
            "goi la", "ten la", "luu la", "dat ten", "do la", "day la", "kia la", "nguoi do la"
        ).any { f.contains(it) }
    }

    private fun isUnrelatedConversation(low: String): Boolean {
        val f = foldVi(low)
        val words = f.split(" ").filter { it.isNotBlank() }
        if (words.size >= 6 && !hasExplicitNamePrefix(low)) return true
        return listOf(
            "toc do", "nuoc mat", "ac quy", "xang", "nhiet do", "may gio", "thoi tiet",
            "mo nhac", "tat nhac", "chi duong", "dan duong", "kiem tra xe", "loi xe"
        ).any { f.contains(it) }
    }

    private fun isConfirmPhrase(low: String): Boolean {
        return listOf(
            "đúng rồi", "đúng", "chuẩn", "ok", "ô kê", "lưu đi",
            "xác nhận", "phải rồi", "chính xác", "ừ lưu", "vâng đúng"
        ).any { low == it || low.startsWith("$it ") || low.contains(" $it") }
    }

    private fun extractSpokenName(raw: String): String? {
        var s = raw.trim().lowercase(Locale("vi", "VN"))
        for (prefixRgx in NAME_PREFIX_REGEXES) {
            val m = prefixRgx.find(s)
            if (m != null) {
                val after = s.substring(m.range.last + 1).trim()
                if (after.isNotBlank()) {
                    s = after
                    break
                }
            }
        }
        s = s.replace(REGEX_NAME_NOISE, " ")
            .replace(REGEX_NAME_PUNCT, " ")
            .replace(REGEX_WHITESPACE, " ")
            .trim()

        val words = s.split(" ").filter { it.isNotBlank() }
        if (words.isEmpty() || words.size > 5) return null
        return words.joinToString(" ")
    }

    companion object {
        private val dropLogLock = Any()
        private val recentDropLog = ArrayDeque<String>()

        @Volatile
        var onDropLogged: ((reason: String, spoken: String) -> Unit)? = null

        fun recordDrop(reason: String, spoken: String) {
            val ts = java.text.SimpleDateFormat("HH:mm:ss", Locale.US).format(java.util.Date())
            val line = "[$ts] 🚫 BỊ CHẶN ($reason): “$spoken”"
            synchronized(dropLogLock) {
                recentDropLog.addLast(line)
                while (recentDropLog.size > 30) recentDropLog.removeFirst()
            }
            onDropLogged?.invoke(reason, spoken)
        }

        fun getRecentDrops(): List<String> = synchronized(dropLogLock) { recentDropLog.toList() }

        private const val NAMING_TIMEOUT_MS = 22_000L
        private const val STRANGER_ASK_COOLDOWN_MS = 360_000L
        private const val FOLLOW_UP_WINDOW_MS = 25_000L
        private const val QUEUED_FOLLOW_UP_TTL_MS = 45_000L
        private const val UNCLEAR_ASK_COOLDOWN_MS = 10_000L

        private val INTENT_CHANGE_PHRASES = listOf(
            "khoan da", "khoan", "doi da", "doi chut", "tu tu", "khong phai", "nham roi", "sai roi",
            "doi cau hoi", "hoi cai khac", "noi cai khac", "bo qua", "dung doc nua", "thoi bo qua",
            "nghe nay", "nghe day", "chuyen sang", "tra loi cai khac", "khong dung y", "y anh la", "y minh la", "y em la"
        )

        private val FOLLOW_UP_QUESTION_HINTS = listOf(
            "may gio", "bao nhieu", "o dau", "the nao", "tai sao", "vi sao", "la gi", "la ai",
            "con gi", "the con", "vay con", "ke tiep", "noi tiep", "noi ro", "giai thich", "vi du",
            "thoi tiet", "nhiet do", "xang", "lop", "ac quy", "nuoc mat", "toc do", "bao xa"
        )

        private val NOISE_ONLY_FILLERS = setOf(
            "a", "o", "e", "i", "u", "uh", "um", "ah", "oh", "ha", "ho", "hi", "he", "ua", "oi", "ay", "da", "vang",
            "nhi", "nhe", "nha", "ne", "nay", "day", "roi", "the", "vay", "la", "cai", "mot", "thi", "ma", "va"
        )

        private val SHORT_VALID_SINGLE_WORDS = setOf(
            "co", "khong", "ok", "thoi", "dung", "tiep", "hat", "tho", "bat", "tat"
        )

        private val ASR_OFFLINE_HALLUCINATIONS = listOf(
            "cảm ơn các bạn đã theo dõi", "cảm ơn các bạn đã xem", "cảm ơn đã xem",
            "hẹn gặp lại các bạn", "hãy đăng ký kênh", "đăng ký kênh", "vui lòng đăng ký",
            "nhạc nền", "tiếng vỗ tay", "tiếng cười",
            "subtitles by", "thank you for watching", "thanks for watching",
            "amara.org", "mbc news", "ghiền mì gõ", "người dịch"
        )
        private val MEDIA_BLEED_BLOCKERS = listOf(
            "hotline", "dat hang", "khuyen mai", "giam gia", "tang truong", "ban tin", "thoi su",
            "phat song", "trai tim", "hy vong", "qua cau", "sang ngang", "mai toc", "nghe tieng mua",
            "xem nhu", "doi thay", "bat mi", "bi quyet", "chi duong loi", "kinh te", "tap sau",
            "chuyen doi so", "dong gop y kien", "cua so", "cua xe", "dieu hoa", "quat ghe sau",
            "dat mua", "toan quoc", "truyen hinh", "doi bong", "qua khu"
        )
        private val STRICT_MUSIC_TARGETS = listOf(
            "nhac", "bai", "zing", "youtube", "spotify", "radio", "fm", "vietmap", "google",
            "ban do", "map", "maps", "cam", "camera", "man hinh", "trang chu", "home",
            "am luong", "loa", "tieng", "do sang", "den led", "vien led", "hud",
            "ung dung", "app", "ram", "bo nho", "zalo", "facebook", "cai dat",
            "xang", "lop", "ac quy", "nuoc mat", "nhiet do", "toc do", "thoi tiet", "may gio", "cuu ho"
        )
        private val STRICT_MUSIC_ACTION_PREFIXES = listOf(
            "mo", "bat", "tat", "dong", "thoat", "phat", "xem", "nghe",
            "chi duong", "dan duong", "tim duong", "di den", "di toi",
            "goi cho", "goi dien", "goi so",
            "tang", "giam", "chinh", "dat", "chuyen", "doi", "qua", "sang",
            "ve", "quay ve", "quay lai", "ra", "chup", "chia doi", "don", "quet", "kiem tra", "doc", "ghi chu", "bo qua"
        )

        private val STRICT_MUSIC_COMMANDS = listOf(
            "tat nhac", "dung nhac", "ngung nhac", "tam dung nhac", "tam dung", "phat tiep", "tiep tuc nhac", "tat loa", "bat loa", "mo loa", "tat tieng", "mo tieng",
            "chuyen bai", "qua bai", "bai tiep theo", "bai tiep", "bai truoc", "next bai",
            "doi bai", "bai khac", "phat bai khac", "nhac khac", "doi nhac", "sang bai", "bai moi", "bo qua quang cao", "tat quang cao",
            "tang am luong", "giam am luong", "van to", "van nho", "to tieng len", "nho tieng xuong", "nho tieng lai",
            "mo nhac", "bat nhac", "mo zing", "mo youtube", "xem youtube", "mo spotify", "mo radio", "mo fm",
            "mo vietmap", "mo google maps", "mo ban do", "mo cai dat", "mo zalo", "mo facebook", "mo trinh duyet",
            "mo cam 360", "tat cam 360", "mo camera 360", "tat camera 360", "mo cam", "tat cam", "cam 360", "camera 360",
            "man hinh chinh", "ve man hinh chinh", "ra man hinh chinh", "quay ve man hinh chinh", "quay lai man hinh chinh",
            "ve man chinh", "ra man chinh", "ve giao dien chinh",
            "ve trang chu", "ra trang chu", "quay ve trang chu", "quay lai trang chu", "trang chu",
            "ve home", "ra home", "nut home", "bam home", "an home",
            "quay lai", "da nhiem", "chia doi man hinh", "chup man hinh",
            "tang do sang", "giam do sang", "do sang man hinh", "che do ban dem", "che do ban ngay", "bao ve mat",
            "bat den led", "tat den led", "bat vien led", "tat vien led", "doi mau led", "bat hud", "tat hud", "an hud", "hien hud",
            "dong ung dung", "tat ung dung", "dong app", "tat app", "thoat ung dung", "thoat app", "dong tat ca",
            "tat man hinh", "bat man hinh", "don ram", "don bo nho",
            "chi duong den", "dan duong den", "chi duong di", "dan duong di", "chi duong", "dan duong",
            "goi cho", "goi dien", "quet loi", "kiem tra loi", "doc loi", "ap suat lop", "thoi tiet", "hanh trinh", "do xang",
            "nuoc lam mat", "may gio roi", "bay gio may gio", "toc do bao nhieu", "con bao nhieu xang", "ac quy bao nhieu"
        )

        private val WAKE_WORDS = listOf(
            "fadil", "pha điu", "pha điêu", "pha đin", "pha diu", "xe ơi", "trợ lý"
        )

        private val WAKE_WORD_REGEXES = listOf(
            Regex("""(?i)(?<![\p{L}\p{N}])vinfast\s+fadil(?![\p{L}\p{N}])"""),
            Regex("""(?i)(?<![\p{L}\p{N}])fadil(?![\p{L}\p{N}])"""),
            Regex("""(?i)(?<![\p{L}\p{N}])pha\s*(điu|điêu|đin|diu)(?![\p{L}\p{N}])"""),
            Regex("""(?i)(?<![\p{L}\p{N}])(xe\s+ơi|trợ\s+lý)(?![\p{L}\p{N}])""")
        )

        private val REGEX_WHITESPACE = Regex("""\s+""")
        private val REGEX_DIACRITICS = Regex("""\p{InCombiningDiacriticalMarks}+""")
        private val REGEX_NON_ALNUM_SPACE = Regex("""[^a-z0-9\s]""")
        private val PHONETIC_WAKE_REGEXES = listOf(
            Regex("""(?i)(?<![\p{L}\p{N}])(vinfast\s+)?(fadil|pha\s*điu|pha\s*điêu|pha\s*đin|pha\s*diu|pha\s*đi|fa\s*điu|fa\s*diu|pha\s*dêu|va\s*điu|ba\s*điu)(?![\p{L}\p{N}])"""),
            Regex("""(?i)(?<![\p{L}\p{N}])(con\s*vợ|vợ\s*hai|vợ\s*ơi|xe\s*ơi|trợ\s*lý|ô\s*tô\s*ơi)(?![\p{L}\p{N}])""")
        )
        private val REGEX_LEADING_PUNCT = Regex("""^[\s,.:;!?]+""")
        private val REGEX_LEADING_GREETING = Regex("""^(?i)(ơi|này|nhé|nha|ạ|à|ê|alo|a lô|chào|hey|hi)(?![\p{L}\p{N}])[\s,.:;!?]*""")
        private val REGEX_TRAILING_PARTICLE = Regex("""(?i)(?<![\p{L}\p{N}])(ơi|à|ạ)$""")
        private val REGEX_NAME_NOISE = Regex("""(?i)(?<![\p{L}\p{N}])(nhé|nha|nhỉ|đi|ạ|em ơi|fadil|pha điu)(?![\p{L}\p{N}])""")
        private val STOP_ASSISTANT_PHRASES = setOf(
            "thoi", "thoi di", "thoi nhe", "thoi nha", "thoi dung", "thoi dung noi", "thoi dung noi nua",
            "dung", "dung lai", "dung doc", "dung noi", "dung noi nua", "ngung", "ngung noi", "ngung doc",
            "im", "im di", "im lang", "im nao", "tat tieng", "tat loa",
            "du roi", "ok du roi", "duoc roi", "ok duoc roi", "thoi duoc roi",
            "khong can nua", "khong can dau", "thoi khong can", "cam on du roi"
        )
        private val REGEX_NAME_PUNCT = Regex("""[,.:;!?"]+""")
        private val NAME_PREFIX_REGEXES = listOf(
            "gọi vị khách này là", "gọi người đó là", "sửa lại thành",
            "người đó là", "lưu tên là", "đặt tên là", "không phải",
            "sửa thành", "đổi thành", "nhầm rồi", "sai rồi",
            "gọi là", "lưu là", "tên là", "đó là", "đấy là", "kia là", "là"
        ).map { p -> Regex("(?i)(?:^|\\s)" + Regex.escape(p) + "\\s+") }
    }
}
