package com.fadil.obdhud.assistant

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import java.util.Random
import kotlin.math.PI
import kotlin.math.sin

/**
 * Bộ giả lập tiếng ồn khoang xe thực tế bằng PCM 16kHz thời gian thực (không cần file mp3)
 * phục vụ thu mẫu giọng nói Chủ xe chuẩn xác trong nhiều điều kiện lái xe khác nhau.
 */
object CabinNoiseSimulator {

    enum class NoiseScenario(
        val title: String,
        val shortLabel: String,
        val sampleSentence: String,
        val tip: String
    ) {
        QUIET(
            title = "1. Yên tĩnh (Giọng chuẩn gốc)",
            shortLabel = "Yên tĩnh",
            sampleSentence = "Xin chào VinFast Fadil, hôm nay nhiệt độ máy bao nhiêu độ rồi em?",
            tip = "Nói tự nhiên, rõ ràng như lúc xe đang đỗ nổ cầm chừng."
        ),
        ENGINE_AC(
            title = "2. Tiếng động cơ & gió điều hòa",
            shortLabel = "Động cơ + Quạt gió",
            sampleSentence = "Fadil ơi, dẫn đường về nhà giúp anh nhé, đường có tắc không?",
            tip = "Loa sẽ phát tiếng ù máy + gió điều hòa nhẹ — nói bình thường như đang bật AC."
        ),
        ROAD_TIRES(
            title = "3. Tiếng ồn lốp & mặt đường chạy nhanh",
            shortLabel = "Ồn lốp + Đường",
            sampleSentence = "Mở nhạc Zing MP3 nghe cho vui đi em, kiểm tra tốc độ giúp anh!",
            tip = "Loa sẽ phát tiếng rền mặt đường 60–80 km/h — nói to vừa phải như khi đi cao tốc."
        ),
        CABIN_MUSIC(
            title = "4. Tiếng nhạc nền nhẹ trong xe",
            shortLabel = "Có nhạc nền",
            sampleSentence = "Hôm nay thời tiết ngoài trời thế nào, có mưa không em ơi?",
            tip = "Loa sẽ phát giai điệu nhạc nền nhẹ — nói rõ để AI tách giọng bạn khỏi tiếng loa."
        ),
        SOFT_VOICE(
            title = "5. Giọng nói nhỏ / thì thầm tự nhiên",
            shortLabel = "Giọng nói nhỏ",
            sampleSentence = "Giảm âm lượng nhỏ xuống một chút nhé em, chạy êm thôi.",
            tip = "Nói nhỏ nhẹ như khi trên xe có người đang ngủ — giúp AI nhạy với giọng trầm/nhỏ của bạn."
        )
    }

    private const val SAMPLE_RATE = 16_000
    @Volatile private var running = false
    private var workerThread: Thread? = null

    fun start(scenario: NoiseScenario) {
        stop()
        if (scenario == NoiseScenario.QUIET) return
        running = true
        workerThread = Thread({
            var track: AudioTrack? = null
            try {
                val minBuf = AudioTrack.getMinBufferSize(
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(3200)
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
                val fmt = AudioFormat.Builder()
                    .setSampleRate(SAMPLE_RATE)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
                track = AudioTrack.Builder()
                    .setAudioAttributes(attrs)
                    .setAudioFormat(fmt)
                    .setBufferSizeInBytes(minBuf * 2)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
                if (track.state != AudioTrack.STATE_INITIALIZED) return@Thread
                track.play()

                val chunk = ShortArray(1600) // 100ms
                val rnd = Random(42L)
                var sampleIdx = 0L
                var lp1 = 0.0
                var lp2 = 0.0
                val chords = arrayOf(
                    doubleArrayOf(261.63, 329.63, 392.00), // C
                    doubleArrayOf(220.00, 261.63, 329.63), // Am
                    doubleArrayOf(174.61, 220.00, 261.63), // F
                    doubleArrayOf(196.00, 246.94, 293.66)  // G
                )

                while (running) {
                    for (i in chunk.indices) {
                        val t = sampleIdx.toDouble() / SAMPLE_RATE.toDouble()
                        val white = rnd.nextDouble() * 2.0 - 1.0
                        val sig = when (scenario) {
                            NoiseScenario.QUIET -> 0.0
                            NoiseScenario.ENGINE_AC -> {
                                // Tiếng ù máy 82Hz + họa âm 164Hz + tiếng gió quạt điều hòa lọc thông thấp
                                lp1 = lp1 * 0.86 + white * 0.14
                                val engine = 0.42 * sin(2.0 * PI * 82.0 * t) + 0.18 * sin(2.0 * PI * 164.0 * t)
                                (engine * 0.45 + lp1 * 0.95) * 0.20
                            }
                            NoiseScenario.ROAD_TIRES -> {
                                // Tiếng rền lốp & nhám mặt đường 100-450Hz có dao động nhẹ
                                lp1 = lp1 * 0.78 + white * 0.22
                                lp2 = lp2 * 0.93 + lp1 * 0.07
                                val mod = 0.85 + 0.15 * sin(2.0 * PI * 2.4 * t)
                                val rumble = 0.30 * sin(2.0 * PI * 115.0 * t)
                                ((lp1 - lp2 * 0.35) * 1.15 + rumble * 0.35) * mod * 0.24
                            }
                            NoiseScenario.CABIN_MUSIC -> {
                                // Hợp âm nhạc nền nhẹ nhàng + nhịp bass mềm
                                val chordIdx = ((t / 1.2).toInt()) % chords.size
                                val notes = chords[chordIdx]
                                val beatEnv = 0.65 + 0.35 * sin(2.0 * PI * 1.8 * t)
                                var chordSum = 0.0
                                for (f in notes) {
                                    chordSum += sin(2.0 * PI * f * t)
                                }
                                val bass = sin(2.0 * PI * (notes[0] * 0.5) * t)
                                ((chordSum / notes.size) * 0.65 + bass * 0.35) * beatEnv * 0.22
                            }
                            NoiseScenario.SOFT_VOICE -> {
                                // Tiếng nền khoang xe cực nhẹ khi nổ cầm chừng
                                lp1 = lp1 * 0.90 + white * 0.10
                                (0.25 * sin(2.0 * PI * 75.0 * t) + lp1 * 0.55) * 0.08
                            }
                        }
                        val pcmVal = (sig * 32767.0).toInt().coerceIn(-32767, 32767)
                        chunk[i] = pcmVal.toShort()
                        sampleIdx++
                    }
                    if (!running) break
                    val written = runCatching { track.write(chunk, 0, chunk.size) }.getOrDefault(-1)
                    if (written < 0) break
                }
            } catch (_: Throwable) {
            } finally {
                runCatching { track?.stop() }
                runCatching { track?.release() }
            }
        }, "Fadil-CabinNoiseSim").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running = false
        val t = workerThread
        workerThread = null
        if (t != null) {
            runCatching { t.interrupt() }
            runCatching { t.join(300L) }
        }
    }
}
