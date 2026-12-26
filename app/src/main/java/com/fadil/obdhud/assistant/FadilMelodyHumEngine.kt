package com.fadil.obdhud.assistant

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import java.text.Normalizer
import java.util.Locale
import kotlin.concurrent.thread
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Động cơ Tự Phổ Nhạc & Ngân Nga 100% Offline (Formant Vocal Hum + Pentatonic/Pop Composer):
 * - Tự phổ giai điệu theo dấu thanh Tiếng Việt (sắc/ngã lên cao, hỏi luyến, huyền/nặng xuống trầm, ngang giữ nhịp)
 *   hoặc sáng tác theo tâm trạng (Tây Bắc Ngũ Cung, Chill Đêm Khuya, Vui Tươi Đường Thoáng).
 * - Tổng hợp giọng ngân nga ấm áp ("ưm... ơ... à...") bằng bộ hài âm thanh quản lọc formant nguyên âm,
 *   kết hợp trượt nốt mượt (portamento), rung giọng tự nhiên (vibrato ~5.3Hz) và hợp âm piano điện nhẹ.
 * - Phát PCM 16-bit 16kHz qua AudioTrack và đẩy trực tiếp khung âm thanh sang Visualizer 96 cột nốt nhạc.
 */
object FadilMelodyHumEngine {

    enum class HumStyle(val labelVi: String) {
        TAY_BAC("Ngũ cung Tây Bắc"),
        CHILL_NIGHT("Ballad Chill đêm khuya"),
        HAPPY_CRUISE("Pop vui tươi đường thoáng"),
        CUSTOM_TEXT("Phổ nhạc theo lời anh đọc")
    }

    data class NoteEvent(
        val midiNote: Int,       // <= 0 nghĩa là dấu lặng
        val durationBeats: Float,
        val chordRootMidi: Int = -1,
        val vowelBlend: Float = 0.25f // 0f = "ưm" kín, 0.5f = "ơ" ấm, 1f = "à" mở
    )

    private const val SAMPLE_RATE = 16_000
    private const val CHUNK_SAMPLES = 512
    private val REGEX_LYRIC_PUNCT = Regex("""[,.!?;:()"\-]+""")
    private val REGEX_WHITESPACE = Regex("""\s+""")

    @Volatile private var playThread: Thread? = null
    @Volatile private var stopRequested = false
    @Volatile var isHumming: Boolean = false
        private set

    @Volatile private var padThread: Thread? = null
    @Volatile private var padStopRequested = false
    @Volatile var isPoetryPadPlaying: Boolean = false
        private set

    var onHummingStateChanged: ((Boolean) -> Unit)? = null
    var onVisualizerPcm: ((pcm: ShortArray, len: Int, rms: Float) -> Unit)? = null

    fun stop() {
        stopRequested = true
        playThread?.interrupt()
        playThread = null
        stopSoftPoetryPad()
    }

    /**
     * Bật lớp nhạc đệm ngũ cung / piano điện siêu êm (âm lượng nhỏ ~16%, fade-in/out mượt)
     * chạy phía sau khi TtsAlertEngine tự nhận diện đoạn vần thơ và chuyển sang giọng ngâm thơ.
     * KHÔNG chiếm AudioFocus của TTS để giọng đọc luôn trong trẻo, rõ nét trên loa xe.
     */
    @Synchronized
    fun startSoftPoetryPad(context: Context) {
        if (isPoetryPadPlaying && !padStopRequested) return
        padStopRequested = true
        padThread?.interrupt()
        padStopRequested = false
        val arpMidi = intArrayOf(48, 55, 60, 64, 67, 64, 60, 55, 45, 52, 57, 60, 64, 60, 57, 52, 41, 48, 53, 57, 60, 57, 53, 48, 43, 50, 55, 59, 62, 59, 55, 50)
        padThread = thread(start = true, isDaemon = true, name = "FadilPoetryPad") {
            val myThread = Thread.currentThread()
            var track: AudioTrack? = null
            try {
                isPoetryPadPlaying = true
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
                val minBuf = AudioTrack.getMinBufferSize(
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(CHUNK_SAMPLES * 4)
                track = AudioTrack.Builder()
                    .setAudioAttributes(attrs)
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(minBuf)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
                if (track.state != AudioTrack.STATE_INITIALIZED) return@thread
                track.play()

                val buf = ShortArray(CHUNK_SAMPLES)
                val noteDurSamples = (0.68 * SAMPLE_RATE).toInt()
                var stepIdx = 0
                var sampleInNote = 0
                var masterGain = 0.0
                var phase1 = 0.0
                var phase2 = 0.0
                var padPhase = 0.0
                var curFreq = midiToFreq(arpMidi[0])
                var bassFreq = midiToFreq(48)

                while (!Thread.currentThread().isInterrupted) {
                    val stopping = padStopRequested
                    for (i in 0 until CHUNK_SAMPLES) {
                        if (stopping) {
                            masterGain = (masterGain - 1.0 / (0.45 * SAMPLE_RATE)).coerceAtLeast(0.0)
                        } else {
                            masterGain = (masterGain + 1.0 / (0.65 * SAMPLE_RATE)).coerceAtMost(1.0)
                        }
                        if (sampleInNote >= noteDurSamples) {
                            sampleInNote = 0
                            stepIdx = (stepIdx + 1) % arpMidi.size
                            curFreq = midiToFreq(arpMidi[stepIdx])
                            if (stepIdx % 8 == 0) {
                                bassFreq = midiToFreq(arpMidi[stepIdx])
                            }
                        }
                        val t = sampleInNote.toDouble() / SAMPLE_RATE
                        val pluckEnv = if (sampleInNote < 240) {
                            sampleInNote / 240.0
                        } else {
                            exp(-t * 3.4)
                        }
                        phase1 += 2.0 * PI * curFreq / SAMPLE_RATE
                        phase2 += 2.0 * PI * (curFreq * 2.0) / SAMPLE_RATE
                        padPhase += 2.0 * PI * bassFreq / SAMPLE_RATE
                        if (phase1 > 2.0 * PI) phase1 -= 2.0 * PI
                        if (phase2 > 2.0 * PI) phase2 -= 2.0 * PI
                        if (padPhase > 2.0 * PI) padPhase -= 2.0 * PI

                        val harp = (sin(phase1) * 0.72 + sin(phase2) * 0.16) * pluckEnv
                        val warmBass = sin(padPhase) * 0.24
                        val sig = ((harp + warmBass) * masterGain * 0.17 * 26_000.0)
                            .toInt()
                            .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                            .toShort()
                        buf[i] = sig
                        sampleInNote++
                    }
                    track.write(buf, 0, CHUNK_SAMPLES)
                    onVisualizerPcm?.let { cb ->
                        var sumSq = 0.0
                        for (i in 0 until CHUNK_SAMPLES) {
                            val v = buf[i].toDouble()
                            sumSq += v * v
                        }
                        cb(buf, CHUNK_SAMPLES, sqrt(sumSq / CHUNK_SAMPLES).toFloat())
                    }
                    if (stopping && masterGain <= 0.001) break
                }
            } catch (_: Throwable) {
            } finally {
                runCatching { track?.stop() }
                runCatching { track?.release() }
                if (padThread === myThread) {
                    isPoetryPadPlaying = false
                    padThread = null
                }
            }
        }
    }

    fun stopSoftPoetryPad() {
        padStopRequested = true
    }

    /**
     * Phổ nhạc & ngân nga theo phong cách hoặc trực tiếp từ câu thơ/lời nói của người lái.
     * Trả về chuỗi mô tả ngắn để hiện lên thẻ HUD.
     */
    fun playComposedHum(
        context: Context,
        style: HumStyle,
        customLyric: String? = null,
        onStatus: ((header: String, body: String) -> Unit)? = null,
        startDelayMs: Long = 0L
    ): String {
        stop()
        val cleanedLyric = customLyric?.trim().orEmpty()
        val useCustom = cleanedLyric.length >= 4 && style == HumStyle.CUSTOM_TEXT
        val (bpm, notes, summary) = if (useCustom) {
            composeFromVietnameseText(cleanedLyric)
        } else {
            composePresetMelody(style)
        }

        val appCtx = context.applicationContext
        stopRequested = false
        onStatus?.invoke("🎵 Fadil ngân nga • ${style.labelVi}", summary)

        playThread = thread(start = true, isDaemon = true, name = "FadilMelodyHum") {
            val myThread = Thread.currentThread()
            val am = appCtx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
            if (startDelayMs > 0L) {
                var waited = 0L
                while (waited < startDelayMs && !stopRequested && !Thread.currentThread().isInterrupted) {
                    val step = minOf(80L, startDelayMs - waited)
                    try { Thread.sleep(step) } catch (_: InterruptedException) { return@thread }
                    waited += step
                }
                if (stopRequested || Thread.currentThread().isInterrupted) return@thread
            }

            val focusReq = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(attrs)
                .setAcceptsDelayedFocusGain(false)
                .setOnAudioFocusChangeListener { change ->
                    // Chỉ dừng khi bị app khác chiếm hẳn loa (AUDIOFOCUS_LOSS); không tự ngắt khi TTS nội bộ phát lời giới thiệu
                    if (change == AudioManager.AUDIOFOCUS_LOSS) {
                        stopRequested = true
                    }
                }
                .build()

            var track: AudioTrack? = null
            try {
                runCatching { am?.requestAudioFocus(focusReq) }
                isHumming = true
                onHummingStateChanged?.invoke(true)

                val minBuf = AudioTrack.getMinBufferSize(
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(CHUNK_SAMPLES * 4)

                track = AudioTrack.Builder()
                    .setAudioAttributes(attrs)
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(minBuf)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()

                if (track.state != AudioTrack.STATE_INITIALIZED) return@thread
                runCatching { track.setVolume(AudioTrack.getMaxVolume()) }
                track.play()
                renderAndStreamNotes(track, notes, bpm)
            } catch (_: Throwable) {
            } finally {
                runCatching { track?.stop() }
                runCatching { track?.release() }
                runCatching { am?.abandonAudioFocusRequest(focusReq) }
                if (playThread === myThread) {
                    isHumming = false
                    playThread = null
                    onHummingStateChanged?.invoke(false)
                }
            }
        }
        return summary
    }

    /**
     * Phổ giai điệu dựa trên dấu thanh tiếng Việt từng âm tiết:
     * - Sắc / Ngã: đi lên (+2 / +3 bậc thang âm)
     * - Hỏi: luyến nhẹ xuống rồi lên
     * - Huyền / Nặng: đi xuống (-1 / -2 bậc)
     * - Ngang: bước mượt hoặc giữ nốt
     * - Kết câu tự ngân dài 2.2 phách về nốt chủ âm.
     */
    private fun composeFromVietnameseText(lyric: String): Triple<Float, List<NoteEvent>, String> {
        // Thang âm Ngũ cung trưởng ấm áp (C4..E5): C4, D4, E4, G4, A4, C5, D5, E5
        val scale = intArrayOf(60, 62, 64, 67, 69, 72, 74, 76)
        val chordRoots = intArrayOf(48, 45, 41, 43) // C3, A2, F2, G2
        val syllables = lyric
            .replace(REGEX_LYRIC_PUNCT, " | ")
            .split(REGEX_WHITESPACE)
            .filter { it.isNotBlank() }
            .take(28)

        val notes = mutableListOf<NoteEvent>()
        var idx = 2 // Bắt đầu từ E4 ấm áp
        var chordStep = 0
        var wordInPhrase = 0

        for (i in syllables.indices) {
            val tok = syllables[i]
            if (tok == "|") {
                if (notes.isNotEmpty()) {
                    val last = notes.removeAt(notes.lastIndex)
                    notes.add(last.copy(durationBeats = (last.durationBeats + 0.75f).coerceAtMost(2.5f)))
                }
                notes.add(NoteEvent(0, 0.5f))
                wordInPhrase = 0
                chordStep++
                continue
            }

            val tone = detectVietnameseTone(tok)
            val delta = when (tone) {
                Tone.SAC -> 2
                Tone.NGA -> 2
                Tone.HOI -> -1
                Tone.HUYEN -> -1
                Tone.NANG -> -2
                Tone.NGANG -> if (wordInPhrase % 2 == 0) 0 else 1
            }
            idx = (idx + delta).coerceIn(0, scale.lastIndex)
            val isLast = i == syllables.lastIndex
            if (isLast) idx = 0 // Kết êm về nốt chủ âm C4

            val dur = when {
                isLast -> 2.4f
                tone == Tone.NANG -> 0.65f
                tone == Tone.HOI -> 1.15f
                wordInPhrase % 4 == 3 -> 1.35f
                else -> 0.85f
            }
            val vowel = when (tone) {
                Tone.SAC, Tone.NGA -> 0.65f
                Tone.HUYEN, Tone.NANG -> 0.15f
                else -> 0.35f
            }
            val chord = if (wordInPhrase == 0 || wordInPhrase % 4 == 0) {
                chordRoots[(chordStep++) % chordRoots.size]
            } else -1

            notes.add(NoteEvent(scale[idx], dur, chord, vowel))
            wordInPhrase++
        }

        if (notes.isEmpty()) {
            return composePresetMelody(HumStyle.TAY_BAC)
        }
        val preview = if (lyric.length > 48) lyric.take(48) + "…" else lyric
        return Triple(88f, notes, "Phổ giai điệu ngũ cung cho câu: “$preview”")
    }

    private fun composePresetMelody(style: HumStyle): Triple<Float, List<NoteEvent>, String> {
        val rng = Random(System.currentTimeMillis())
        return when (style) {
            HumStyle.TAY_BAC -> {
                // Ngũ cung Tây Bắc (C4 D4 E4 G4 A4 C5 D5), nhịp 82 BPM sâu lắng
                val phrases = listOf(
                    listOf(
                        NoteEvent(64, 1.0f, 48, 0.25f), NoteEvent(67, 0.75f, -1, 0.45f), NoteEvent(69, 0.75f, -1, 0.55f), NoteEvent(72, 1.5f, 45, 0.70f),
                        NoteEvent(69, 0.75f, -1, 0.40f), NoteEvent(67, 0.75f, -1, 0.35f), NoteEvent(64, 1.5f, 41, 0.25f), NoteEvent(0, 0.5f),
                        NoteEvent(62, 0.75f, 43, 0.25f), NoteEvent(64, 0.75f, -1, 0.35f), NoteEvent(67, 1.0f, -1, 0.50f), NoteEvent(64, 1.0f, 45, 0.35f),
                        NoteEvent(62, 1.0f, 43, 0.25f), NoteEvent(60, 2.5f, 48, 0.20f)
                    ),
                    listOf(
                        NoteEvent(67, 1.0f, 48, 0.40f), NoteEvent(69, 0.75f, -1, 0.50f), NoteEvent(72, 1.25f, 41, 0.65f), NoteEvent(74, 1.0f, -1, 0.75f),
                        NoteEvent(72, 1.0f, 43, 0.55f), NoteEvent(69, 0.75f, -1, 0.40f), NoteEvent(67, 1.75f, 48, 0.35f), NoteEvent(0, 0.5f),
                        NoteEvent(69, 0.75f, 45, 0.45f), NoteEvent(67, 0.75f, -1, 0.35f), NoteEvent(64, 1.0f, 41, 0.30f), NoteEvent(62, 1.0f, 43, 0.25f),
                        NoteEvent(60, 2.5f, 48, 0.20f)
                    )
                )
                Triple(82f, phrases[rng.nextInt(phrases.size)], "Giai điệu Ngũ cung Tây Bắc êm dịu (82 BPM)...")
            }
            HumStyle.CHILL_NIGHT -> {
                // Ballad Thứ êm dịu (A minor pentatonic: A3 C4 D4 E4 G4 A4), 74 BPM
                val notes = listOf(
                    NoteEvent(64, 1.25f, 45, 0.25f), NoteEvent(67, 0.75f, -1, 0.40f), NoteEvent(69, 1.5f, 41, 0.55f), NoteEvent(67, 0.5f, -1, 0.35f),
                    NoteEvent(64, 1.5f, 48, 0.25f), NoteEvent(62, 1.0f, 43, 0.20f), NoteEvent(0, 0.5f),
                    NoteEvent(60, 1.0f, 41, 0.25f), NoteEvent(62, 0.75f, -1, 0.30f), NoteEvent(64, 1.25f, 48, 0.45f), NoteEvent(62, 0.75f, 43, 0.25f),
                    NoteEvent(57, 2.6f, 45, 0.18f)
                )
                Triple(74f, notes, "Điệu Ballad Chill đêm khuya nhẹ nhàng (74 BPM)...")
            }
            HumStyle.HAPPY_CRUISE, HumStyle.CUSTOM_TEXT -> {
                // Pop vui tươi đường thoáng (C major), 104 BPM
                val notes = listOf(
                    NoteEvent(60, 0.75f, 48, 0.35f), NoteEvent(64, 0.75f, -1, 0.45f), NoteEvent(67, 1.0f, -1, 0.55f), NoteEvent(69, 0.75f, 41, 0.65f),
                    NoteEvent(67, 0.75f, -1, 0.50f), NoteEvent(64, 1.0f, 48, 0.40f), NoteEvent(0, 0.5f),
                    NoteEvent(62, 0.75f, 43, 0.35f), NoteEvent(64, 0.75f, -1, 0.45f), NoteEvent(67, 0.75f, -1, 0.55f), NoteEvent(72, 1.25f, 45, 0.70f),
                    NoteEvent(69, 0.75f, 41, 0.55f), NoteEvent(67, 0.75f, 43, 0.45f), NoteEvent(72, 2.0f, 48, 0.50f)
                )
                Triple(104f, notes, "Giai điệu Pop vui tươi chạy đường thoáng (104 BPM)...")
            }
        }
    }

    private fun renderAndStreamNotes(track: AudioTrack, notes: List<NoteEvent>, bpm: Float) {
        val secPerBeat = 60.0 / bpm.coerceIn(55f, 140f)
        val outBuf = ShortArray(CHUNK_SAMPLES)
        var outPos = 0

        var voicePhase = 0.0
        var vibPhase = 0.0
        var currentFreq = midiToFreq(notes.firstOrNull { it.midiNote > 0 }?.midiNote ?: 64)
        var chordPhase1 = 0.0
        var chordPhase2 = 0.0
        var chordPhase3 = 0.0
        var chordF1 = midiToFreq(48)
        var chordF2 = midiToFreq(52)
        var chordF3 = midiToFreq(55)
        var chordEnv = 0.0
        var lpState = 0.0

        for (ev in notes) {
            if (stopRequested || Thread.currentThread().isInterrupted) break
            val totalSamples = (ev.durationBeats * secPerBeat * SAMPLE_RATE).toInt().coerceAtLeast(800)
            val isRest = ev.midiNote <= 0
            val targetFreq = if (isRest) currentFreq else midiToFreq(ev.midiNote)

            if (ev.chordRootMidi > 0) {
                chordF1 = midiToFreq(ev.chordRootMidi)
                chordF2 = midiToFreq(ev.chordRootMidi + 4)
                chordF3 = midiToFreq(ev.chordRootMidi + 7)
                chordEnv = 1.0
            }

            val attackSamples = (0.055 * SAMPLE_RATE).toInt().coerceAtMost(totalSamples / 3)
            val releaseSamples = (0.095 * SAMPLE_RATE).toInt().coerceAtMost(totalSamples / 3)
            val vibDelaySamples = (0.18 * SAMPLE_RATE).toInt()
            val vBlend = ev.vowelBlend.toDouble().coerceIn(0.0, 1.0)

            for (s in 0 until totalSamples) {
                if (stopRequested) break
                // Trượt cao độ mượt (portamento) giống giọng người ngân
                currentFreq += (targetFreq - currentFreq) * 0.0045

                // Rung giọng nhẹ (vibrato 5.3Hz) xuất hiện sau 180ms trên các nốt ngân dài
                vibPhase += 2.0 * PI * 5.3 / SAMPLE_RATE
                val vibDepth = if (s > vibDelaySamples) {
                    val ramp = ((s - vibDelaySamples).toDouble() / (0.25 * SAMPLE_RATE)).coerceIn(0.0, 1.0)
                    0.0065 * ramp
                } else 0.0
                val instFreq = currentFreq * (1.0 + vibDepth * sin(vibPhase))

                // Đường bao biên độ mượt cho giọng ngân
                val env = when {
                    isRest -> 0.0
                    s < attackSamples -> s.toDouble() / attackSamples
                    s > totalSamples - releaseSamples -> ((totalSamples - s).toDouble() / releaseSamples).coerceAtLeast(0.0)
                    else -> 1.0 - 0.12 * ((s - attackSamples).toDouble() / totalSamples)
                }

                // Tổng hợp âm sắc ngân nga ("ưm / ơ / à") bằng tổ hợp hài âm lọc formant mềm
                voicePhase += 2.0 * PI * instFreq / SAMPLE_RATE
                if (voicePhase > 2.0 * PI) voicePhase -= 2.0 * PI
                val h1 = sin(voicePhase) * 0.62
                val h2 = sin(voicePhase * 2.0) * (0.24 + 0.14 * vBlend)
                val h3 = sin(voicePhase * 3.0) * (0.11 + 0.12 * vBlend)
                val h4 = sin(voicePhase * 4.0) * (0.04 + 0.08 * vBlend)
                val h5 = sin(voicePhase * 5.0) * (0.015 + 0.04 * vBlend)
                val rawVoice = (h1 + h2 + h3 + h4 + h5) * env

                // Lọc thông thấp nhẹ mô phỏng khoang miệng khép ấm nhưng rõ tiếng trong khoang ô tô
                val lpAlpha = 0.28 + 0.20 * vBlend
                lpState += (rawVoice - lpState) * lpAlpha

                // Đệm hợp âm piano điện ấm áp phía sau
                chordPhase1 += 2.0 * PI * chordF1 / SAMPLE_RATE
                chordPhase2 += 2.0 * PI * chordF2 / SAMPLE_RATE
                chordPhase3 += 2.0 * PI * chordF3 / SAMPLE_RATE
                chordEnv *= 0.99992
                val pad = (sin(chordPhase1) + 0.65 * sin(chordPhase2) + 0.55 * sin(chordPhase3)) * 0.13 * chordEnv

                val mixed = ((lpState * 0.78 + pad) * 27_500.0)
                    .toInt()
                    .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                    .toShort()

                outBuf[outPos++] = mixed
                if (outPos >= CHUNK_SAMPLES) {
                    emitChunk(track, outBuf, outPos)
                    outPos = 0
                }
            }
        }
        if (outPos > 0 && !stopRequested) {
            emitChunk(track, outBuf, outPos)
        }
    }

    private fun emitChunk(track: AudioTrack, buf: ShortArray, len: Int) {
        track.write(buf, 0, len)
        onVisualizerPcm?.let { cb ->
            var sumSq = 0.0
            for (i in 0 until len) {
                val v = buf[i].toDouble()
                sumSq += v * v
            }
            val rms = sqrt(sumSq / len).toFloat()
            cb(buf, len, rms)
        }
    }

    private fun midiToFreq(midi: Int): Double = 440.0 * 2.0.pow((midi - 69) / 12.0)

    private enum class Tone { NGANG, SAC, HUYEN, HOI, NGA, NANG }

    private fun detectVietnameseTone(syllable: String): Tone {
        val nfd = Normalizer.normalize(syllable.lowercase(Locale("vi", "VN")), Normalizer.Form.NFD)
        return when {
            nfd.contains('́') -> Tone.SAC   // dấu sắc
            nfd.contains('̀') -> Tone.HUYEN // dấu huyền
            nfd.contains('̉') -> Tone.HOI   // dấu hỏi
            nfd.contains('̃') -> Tone.NGA   // dấu ngã
            nfd.contains('̣') -> Tone.NANG  // dấu nặng
            else -> Tone.NGANG
        }
    }
}
