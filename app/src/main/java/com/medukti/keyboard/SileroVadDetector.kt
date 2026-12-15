package com.medukti.keyboard

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.LongBuffer

/**
 * Cached Silero VAD v6 (16 kHz opset-15, zero-If-node graph) detector.
 * Shares one compiled OrtSession across keyboard opens and maintains the 64-sample
 * rolling context + [2, 1, 128] LSTM state required by Silero VAD v6.
 */
class SileroVadDetector private constructor(
    private val env: OrtEnvironment,
    private val session: OrtSession
) {
    private val inputBuf: FloatBuffer = ByteBuffer.allocateDirect((CONTEXT_SIZE + FRAME_SIZE) * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer()
    private val stateBuf: FloatBuffer = ByteBuffer.allocateDirect(STATE_ELEMENTS * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer()
    private val srBuf: LongBuffer = ByteBuffer.allocateDirect(8)
        .order(ByteOrder.nativeOrder()).asLongBuffer()

    private val contextData = FloatArray(CONTEXT_SIZE)
    private val stateData = FloatArray(STATE_ELEMENTS)

    fun reset() {
        contextData.fill(0f)
        stateData.fill(0f)
    }

    fun predict(frame512: FloatArray): Float {
        if (frame512.size != FRAME_SIZE) return 0f
        var inputTensor: OnnxTensor? = null
        var stateTensor: OnnxTensor? = null
        var srTensor: OnnxTensor? = null
        var res: OrtSession.Result? = null
        return try {
            inputBuf.clear()
            inputBuf.put(contextData)
            inputBuf.put(frame512)
            inputBuf.rewind()

            stateBuf.clear()
            stateBuf.put(stateData)
            stateBuf.rewind()

            srBuf.clear()
            srBuf.put(SAMPLE_RATE)
            srBuf.rewind()

            inputTensor = OnnxTensor.createTensor(env, inputBuf, longArrayOf(1L, (CONTEXT_SIZE + FRAME_SIZE).toLong()))
            stateTensor = OnnxTensor.createTensor(env, stateBuf, longArrayOf(2L, 1L, 128L))
            srTensor = OnnxTensor.createTensor(env, srBuf, longArrayOf())

            res = session.run(mapOf("input" to inputTensor, "state" to stateTensor, "sr" to srTensor))

            @Suppress("UNCHECKED_CAST")
            val probArr = res[0].value as Array<FloatArray>
            val prob = probArr[0][0]

            @Suppress("UNCHECKED_CAST")
            val newState = res[1].value as Array<Array<FloatArray>>
            var idx = 0
            for (i in 0 until 2) {
                val row = newState[i][0]
                for (k in 0 until 128) {
                    stateData[idx++] = row[k]
                }
            }
            System.arraycopy(frame512, FRAME_SIZE - CONTEXT_SIZE, contextData, 0, CONTEXT_SIZE)
            prob
        } catch (_: Exception) {
            0f
        } finally {
            try { res?.close() } catch (_: Exception) {}
            try { inputTensor?.close() } catch (_: Exception) {}
            try { stateTensor?.close() } catch (_: Exception) {}
            try { srTensor?.close() } catch (_: Exception) {}
        }
    }

    fun release() {
        // Shared OrtSession stays cached in memory for zero-lag keyboard switches.
    }

    companion object {
        private const val SAMPLE_RATE = 16000L
        private const val FRAME_SIZE = 512
        private const val CONTEXT_SIZE = 64
        private const val STATE_ELEMENTS = 2 * 1 * 128
        private const val ASSET_NAME = "silero_vad_v6.onnx"

        private val lock = Any()
        @Volatile private var sharedSession: OrtSession? = null

        fun ensureAssetFile(ctx: Context, assetName: String): File {
            val dir = File(ctx.filesDir, "onnx_cache").apply { mkdirs() }
            // Remove legacy v4 model cache on upgrade to free space and avoid stale loads
            val legacy = File(dir, "silero_vad.onnx")
            if (legacy.exists()) {
                try { legacy.delete() } catch (_: Exception) {}
            }
            val out = File(dir, assetName)
            if (!out.exists() || out.length() == 0L) {
                ctx.assets.open(assetName).use { input ->
                    out.outputStream().use { output -> input.copyTo(output) }
                }
            }
            return out
        }

        fun createOrNull(ctx: Context): SileroVadDetector? {
            return try {
                val env = OrtEnvironment.getEnvironment()
                val sess = sharedSession ?: synchronized(lock) {
                    sharedSession ?: run {
                        val file = ensureAssetFile(ctx.applicationContext, ASSET_NAME)
                        val opts = OrtSession.SessionOptions().apply {
                            setIntraOpNumThreads(1)
                            setInterOpNumThreads(1)
                        }
                        env.createSession(file.absolutePath, opts).also { sharedSession = it }
                    }
                }
                SileroVadDetector(env, sess)
            } catch (_: Exception) {
                null
            }
        }
    }
}
