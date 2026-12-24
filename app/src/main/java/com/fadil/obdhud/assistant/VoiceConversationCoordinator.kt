package com.fadil.obdhud.assistant

import com.fadil.obdhud.data.PrefsManager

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
    private val onRouteToAssistant: (spokenText: String, speakerName: String?, isAutoTriggered: Boolean) -> Unit
) {

    private enum class NamingState {
        IDLE,
        AWAITING_NAME_FROM_OWNER,
        AWAITING_NAME_CONFIRMATION
    }

    private data class PendingStranger(
        val embedding: FloatArray,
        val pitchHz: Float,
        val quotedText: String,
        val createdMs: Long
    )

    private var namingState = NamingState.IDLE
    private var pendingStranger: PendingStranger? = null
    private var candidateName: String? = null
    private var stateUpdatedMs = 0L
    private var lastStrangerAskMs = 0L
    private var lastNonOwnerReminderMs = 0L
    private var lastAssistantReplyMs = 0L

    fun onUnifiedUtterance(
        spokenRaw: String,
        sample: SpeakerVoiceprintEngine.VoiceprintSample,
        match: SpeakerVoiceprintStore.MatchResult
    ) {
        val spoken = spokenRaw.trim()
        if (spoken.length < 2) return
        val now = System.currentTimeMillis()

        // Tự hủy phiên hỏi tên nếu quá 50 giây không ai phản hồi
        if (namingState != NamingState.IDLE && now - stateUpdatedMs > NAMING_TIMEOUT_MS) {
            resetNamingState()
        }

        val profile = match.profile
        val owner = voiceprintStore.getOwnerProfile()
        val ownerLabel = owner?.name ?: prefs.driverName

        // 1. Đang trong phiên chờ Chủ xe đặt tên hoặc xác nhận tên người lạ
        if (namingState != NamingState.IDLE && pendingStranger != null) {
            handleOwnerNamingTurn(spoken, profile, ownerLabel, now)
            return
        }

        // 2. Phát hiện giọng LẠ (chưa khớp ai hoặc chưa đặt tên)
        val isUnknownOrUnnamed = profile == null || !profile.isNamed
        if (isUnknownOrUnnamed) {
            if (prefs.curiousStrangerNamingEnabled &&
                owner != null &&
                now - lastStrangerAskMs >= STRANGER_ASK_COOLDOWN_MS &&
                isMeaningfulSentence(spoken)
            ) {
                pendingStranger = PendingStranger(
                    embedding = sample.embedding.copyOf(),
                    pitchHz = sample.pitchHz,
                    quotedText = spoken,
                    createdMs = now
                )
                candidateName = null
                namingState = NamingState.AWAITING_NAME_FROM_OWNER
                stateUpdatedMs = now
                lastStrangerAskMs = now

                val quotedSummary = summarizeNaturally(spoken)
                val ask = "Ơ, ai vừa nói “$quotedSummary” thế ạ? $ownerLabel cho em biết gọi vị khách này là gì để em nhớ nhé, hoặc nói “bỏ qua” cũng được ạ!"
                onUiUpdate("🤔 Fadil tò mò hỏi chủ xe", ask, 11_000L)
                onSpeak(ask, false)
                lastAssistantReplyMs = now
                return
            }

            // Nếu bật "Chỉ trả lời giọng đã đặt tên" -> im lặng với người lạ
            if (prefs.onlyReplyNamedVoices && voiceprintStore.hasAnyNamedProfile()) {
                return
            }
        }

        // 3. Kiểm tra quyền trả lời của hồ sơ giọng nói này
        if (profile != null && !profile.allowReply) {
            return
        }

        // 4. Chế độ chỉ trả lời khi gọi "Fadil" vs Rảnh tay tự nhiên
        var cleanedText = spoken
        if (prefs.wakeWordOnlyMode) {
            val inFollowUpWindow = (now - lastAssistantReplyMs) <= FOLLOW_UP_WINDOW_MS
            val hasWake = containsWakeWord(spoken)
            if (!hasWake && !inFollowUpWindow) {
                return
            }
            if (hasWake) {
                cleanedText = stripWakeWord(spoken)
                if (cleanedText.isBlank()) {
                    val who = profile?.takeIf { it.isNamed }?.name ?: prefs.driverName
                    val lowSpoken = spoken.lowercase()
                    val ack = when {
                        lowSpoken.contains("con vợ") || lowSpoken.contains("con vo") -> "Dạ, con vợ nghe đây $who ơi!"
                        lowSpoken.contains("vợ hai") || lowSpoken.contains("vo hai") -> "Dạ, vợ hai nghe đây $who ơi!"
                        else -> "Dạ, Fadil nghe đây $who ơi!"
                    }
                    onUiUpdate("🎙️ Fadil đang nghe", ack, 5_000L)
                    onSpeak(ack, false)
                    lastAssistantReplyMs = now
                    return
                }
            }
        }

        val speakerName = profile?.takeIf { it.isNamed }?.name
        lastAssistantReplyMs = now
        onRouteToAssistant(cleanedText, speakerName, !prefs.wakeWordOnlyMode)
    }

    private fun handleOwnerNamingTurn(
        spoken: String,
        speaker: SpeakerVoiceprintStore.VoiceProfile?,
        ownerLabel: String,
        now: Long
    ) {
        val pending = pendingStranger ?: run {
            resetNamingState()
            return
        }

        // CHỈ CHỦ XE mới có quyền đặt tên / xác nhận / bỏ qua
        if (speaker == null || !speaker.isOwner) {
            if (now - lastNonOwnerReminderMs >= 9_000L) {
                lastNonOwnerReminderMs = now
                val remind = "Dạ em xin phép chờ $ownerLabel xác nhận cách gọi giúp em nhé!"
                onUiUpdate("👑 Chờ chủ xe xác nhận", remind, 5_500L)
                onSpeak(remind, false)
            }
            return
        }

        val low = spoken.lowercase()
        if (isSkipPhrase(low)) {
            resetNamingState()
            val msg = "Dạ vâng $ownerLabel, em bỏ qua không lưu giọng này ạ!"
            onUiUpdate("👌 Đã bỏ qua", msg, 5_000L)
            onSpeak(msg, false)
            lastAssistantReplyMs = now
            return
        }

        when (namingState) {
            NamingState.AWAITING_NAME_FROM_OWNER -> {
                val extracted = extractSpokenName(spoken)
                if (extracted.isNullOrBlank()) {
                    stateUpdatedMs = now
                    val retry = "Em chưa nghe rõ tên ạ. $ownerLabel nói lại giúp em, ví dụ “gọi là chị Lan”, hoặc nói “bỏ qua” nhé!"
                    onUiUpdate("🤔 Xác nhận tên", retry, 7_500L)
                    onSpeak(retry, false)
                    lastAssistantReplyMs = now
                    return
                }
                candidateName = extracted
                namingState = NamingState.AWAITING_NAME_CONFIRMATION
                stateUpdatedMs = now
                val confirmAsk = "Dạ, em lưu giọng vừa rồi với cách gọi là “$extracted” đúng không ạ? $ownerLabel nói “đúng rồi” để lưu, nói tên khác để sửa, hoặc “bỏ qua” nhé!"
                onUiUpdate("👑 Xác nhận cách gọi: $extracted", confirmAsk, 9_500L)
                onSpeak(confirmAsk, false)
                lastAssistantReplyMs = now
            }

            NamingState.AWAITING_NAME_CONFIRMATION -> {
                val currentCandidate = candidateName
                if (isConfirmPhrase(low) && !currentCandidate.isNullOrBlank()) {
                    voiceprintStore.enrollNamedProfile(
                        name = currentCandidate,
                        embeddings = listOf(pending.embedding),
                        pitchHz = pending.pitchHz,
                        makeOwner = false
                    )
                    resetNamingState()
                    val doneMsg = "Dạ em đã nhớ giọng $currentCandidate rồi ạ! VinFast Fadil kính chào $currentCandidate nhé!"
                    onUiUpdate("✅ Đã lưu giọng: $currentCandidate", doneMsg, 7_500L)
                    onSpeak(doneMsg, false)
                    lastAssistantReplyMs = now
                    return
                }

                // Chủ xe sửa lại tên khác -> cập nhật và hỏi xác nhận lại cho đến khi đúng
                val revised = extractSpokenName(spoken)
                if (!revised.isNullOrBlank()) {
                    candidateName = revised
                    stateUpdatedMs = now
                    val reAsk = "Dạ em sửa lại thành “$revised” đúng không ạ? $ownerLabel xác nhận “đúng rồi” để em lưu nhé!"
                    onUiUpdate("👑 Xác nhận lại: $revised", reAsk, 8_500L)
                    onSpeak(reAsk, false)
                    lastAssistantReplyMs = now
                } else {
                    stateUpdatedMs = now
                    val clarify = "Dạ $ownerLabel muốn em lưu là “${currentCandidate ?: ""}” phải không ạ? Nói “đúng rồi”, nói tên mới hoặc “bỏ qua” nhé!"
                    onUiUpdate("👑 Chờ xác nhận", clarify, 7_500L)
                    onSpeak(clarify, false)
                    lastAssistantReplyMs = now
                }
            }

            NamingState.IDLE -> Unit
        }
    }

    fun resetNamingState() {
        namingState = NamingState.IDLE
        pendingStranger = null
        candidateName = null
        stateUpdatedMs = 0L
    }

    private fun isMeaningfulSentence(text: String): Boolean {
        val words = text.trim().split(Regex("""\s+""")).filter { it.length >= 2 }
        return words.size >= 2 && text.length >= 6
    }

    private fun summarizeNaturally(text: String): String {
        val clean = text.trim().replace(Regex("""\s+"""), " ")
        val words = clean.split(" ")
        if (words.size <= 12) return clean
        return words.take(11).joinToString(" ") + "..."
    }

    private fun containsWakeWord(text: String): Boolean {
        val low = text.lowercase()
        val active = prefs.getActiveWakeWords()
        return active.any { it.isNotBlank() && low.contains(it) }
    }

    private fun stripWakeWord(text: String): String {
        var out = text.trim()
        val active = prefs.getActiveWakeWords().sortedByDescending { it.length }
        for (w in active) {
            if (w.isBlank()) continue
            val pat = Regex("(?i)" + Regex.escape(w))
            out = out.replace(pat, " ")
        }
        return out.replace(Regex("""^[\s,.:;!?ơiàạ]+"""), "")
            .replace(Regex("""\s+"""), " ")
            .trim()
    }

    private fun isSkipPhrase(low: String): Boolean {
        return listOf(
            "bỏ qua", "thôi", "không cần", "đừng lưu", "không lưu",
            "hủy", "kệ đi", "khách lạ", "không phải đâu thôi"
        ).any { low.contains(it) }
    }

    private fun isConfirmPhrase(low: String): Boolean {
        return listOf(
            "đúng rồi", "đúng", "chuẩn", "ok", "ô kê", "lưu đi",
            "xác nhận", "phải rồi", "chính xác", "ừ lưu", "vâng đúng"
        ).any { low == it || low.startsWith("$it ") || low.contains(" $it") }
    }

    private fun extractSpokenName(raw: String): String? {
        var s = raw.trim().lowercase()
        val prefixes = listOf(
            "không phải", "sai rồi", "nhầm rồi", "sửa thành", "sửa lại thành",
            "đổi thành", "gọi là", "gọi người đó là", "gọi vị khách này là",
            "lưu là", "lưu tên là", "đặt tên là", "tên là", "đó là", "đấy là",
            "kia là", "người đó là", "là"
        )
        for (p in prefixes) {
            val idx = s.indexOf(p)
            if (idx >= 0) {
                val after = s.substring(idx + p.length).trim()
                if (after.isNotBlank()) {
                    s = after
                }
            }
        }
        s = s.replace(Regex("""\b(nhé|nha|nhỉ|đi|ạ|em ơi|fadil|pha điu)\b"""), " ")
            .replace(Regex("""[,.:;!?"]+"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()

        val words = s.split(" ").filter { it.isNotBlank() }
        if (words.isEmpty() || words.size > 5) return null
        return words.joinToString(" ")
    }

    companion object {
        private const val NAMING_TIMEOUT_MS = 50_000L
        private const val STRANGER_ASK_COOLDOWN_MS = 25_000L
        private const val FOLLOW_UP_WINDOW_MS = 15_000L

        private val WAKE_WORDS = listOf(
            "fadil", "pha điu", "pha điêu", "pha đin", "pha diu", "xe ơi", "trợ lý"
        )

        private val WAKE_WORD_REGEXES = listOf(
            Regex("""(?i)\bvinfast\s+fadil\b"""),
            Regex("""(?i)\bfadil\b"""),
            Regex("""(?i)\bpha\s*(điu|điêu|đin|diu)\b"""),
            Regex("""(?i)\b(xe\s+ơi|trợ\s+lý)\b""")
        )
    }
}
