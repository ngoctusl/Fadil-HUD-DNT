package com.fadil.obdhud.assistant

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer

/**
 * Bộ lọc giọng người AI Silero VAD chạy bằng ONNX Runtime:
 * - Tự nhận diện định dạng Silero VAD v5 (`state` [2,1,128]) hoặc v4 (`h`, `c` [2,1,64]) qua `inputNames`.
 * - Xử lý từng khung 512 mẫu (32ms ở 16kHz), trả về xác suất giọng người thật `0.0f..1.0f`.
 * - Loại bỏ gần như tuyệt đối tiếng lốp, tiếng gió, quạt điều hòa, còi xe và nhạc nền.
 */
class SileroVadOnnx(private val modelFile: File) {

    private var env: OrtEnvironment? = null
    private var session: OrtSession? = null
    private var isV5 = true
    private var stateV5 = FloatArray(2 * 1 * 128)
    private var hV4 = FloatArray(2 * 1 * 64)
    private var cV4 = FloatArray(2 * 1 * 64)
    private var contextV5 = FloatArray(64)

    val isReady: Boolean
        get() = session != null

    @Synchronized
    fun init(): Boolean {
        if (session != null) return true
        if (!modelFile.exists() || modelFile.length() < 1_000_000L) return false
        return runCatching {
            val e = OrtEnvironment.getEnvironment()
            val opts = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(1)
                setInterOpNumThreads(1)
            }
            val s = e.createSession(modelFile.absolutePath, opts)
            val inputs = s.inputNames
            isV5 = inputs.contains("state")
            env = e
            session = s
            resetState()
            true
        }.getOrDefault(false)
    }

    @Synchronized
    fun resetState() {
        stateV5.fill(0f)
        hV4.fill(0f)
        cV4.fill(0f)
        contextV5.fill(0f)
    }

    /**
     * Tính xác suất giọng nói người (0f..1f) trên khung 512 mẫu PCM 16kHz.
     * Trả về `null` nếu mô hình chưa sẵn sàng (để tự fallback sang DSP).
     */
    @Synchronized
    fun speechProbability(pcm512: ShortArray): Float? {
        val e = env ?: return null
        val s = session ?: return null
        if (pcm512.size < CHUNK_SAMPLES) return null

        return runCatching {
            if (isV5) {
                // Silero VAD v5: ghép 64 mẫu ngữ cảnh trước + 512 mẫu mới = 576 mẫu [1, 576]
                val x = FloatArray(64 + CHUNK_SAMPLES)
                System.arraycopy(contextV5, 0, x, 0, 64)
                for (i in 0 until CHUNK_SAMPLES) {
                    x[64 + i] = pcm512[i] / 32768.0f
                }
                System.arraycopy(x, CHUNK_SAMPLES, contextV5, 0, 64)

                val inputTensor = OnnxTensor.createTensor(e, FloatBuffer.wrap(x), longArrayOf(1L, x.size.toLong()))
                val stateTensor = OnnxTensor.createTensor(e, FloatBuffer.wrap(stateV5), longArrayOf(2L, 1L, 128L))
                val srTensor = OnnxTensor.createTensor(e, LongBuffer.wrap(longArrayOf(16_000L)), longArrayOf(1L))
                try {
                    val res = s.run(mapOf("input" to inputTensor, "state" to stateTensor, "sr" to srTensor))
                    res.use { out ->
                        val probArr = out[0].value as Array<FloatArray>
                        val newState = out[1].value as Array<Array<FloatArray>>
                        var k = 0
                        for (a in 0 until 2) {
                            for (b in 0 until 128) {
                                stateV5[k++] = newState[a][0][b]
                            }
                        }
                        probArr[0][0].coerceIn(0f, 1f)
                    }
                } finally {
                    inputTensor.close()
                    stateTensor.close()
                    srTensor.close()
                }
            } else {
                // Silero VAD v4: input [1, 512], h [2, 1, 64], c [2, 1, 64], sr [1]
                val x = FloatArray(CHUNK_SAMPLES) { i -> pcm512[i] / 32768.0f }
                val inputTensor = OnnxTensor.createTensor(e, FloatBuffer.wrap(x), longArrayOf(1L, CHUNK_SAMPLES.toLong()))
                val hTensor = OnnxTensor.createTensor(e, FloatBuffer.wrap(hV4), longArrayOf(2L, 1L, 64L))
                val cTensor = OnnxTensor.createTensor(e, FloatBuffer.wrap(cV4), longArrayOf(2L, 1L, 64L))
                val srTensor = OnnxTensor.createTensor(e, LongBuffer.wrap(longArrayOf(16_000L)), longArrayOf(1L))
                try {
                    val res = s.run(mapOf("input" to inputTensor, "h" to hTensor, "c" to cTensor, "sr" to srTensor))
                    res.use { out ->
                        val probArr = out[0].value as Array<FloatArray>
                        val hn = out[1].value as Array<Array<FloatArray>>
                        val cn = out[2].value as Array<Array<FloatArray>>
                        var k = 0
                        for (a in 0 until 2) {
                            for (b in 0 until 64) {
                                hV4[k] = hn[a][0][b]
                                cV4[k] = cn[a][0][b]
                                k++
                            }
                        }
                        probArr[0][0].coerceIn(0f, 1f)
                    }
                } finally {
                    inputTensor.close()
                    hTensor.close()
                    cTensor.close()
                    srTensor.close()
                }
            }
        }.getOrNull()
    }

    @Synchronized
    fun close() {
        runCatching { session?.close() }
        session = null
    }

    companion object {
        const val CHUNK_SAMPLES = 512 // 32ms ở 16kHz
    }
}
