package com.medukti.keyboard

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

data class EncodedAudio(
    val bytes: ByteArray,
    val filename: String,
    val mimeType: String,
    val codecLabel: String = "WAV"
)

/**
 * MedUkti v11.0.0 Zero-AAC Audio Codec Engine:
 *  - Fast unmetered Wi-Fi: 100% mathematically lossless FLAC (~2.3x smaller than WAV, Groq's official recommendation)
 *  - Cellular / Hospital Jio / Micro-chunks: 48 kbps Ogg/Opus (~5.3x smaller than WAV, speech-transparent consonants)
 *  - Automatic zero-fail fallback to 16-bit 16 kHz mono WAV if any codec is unavailable.
 */
object AudioEncoder {

    private const val SAMPLE_RATE = 16000
    private const val OPUS_BATCH_BITRATE = 48000 // 48 kbps mono speech = perceptually lossless consonants, 5.3x smaller than WAV
    private const val FLAC_COMPRESSION_LEVEL = 5

    fun isFastUnmeteredWifi(ctx: Context): Boolean {
        return try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        } catch (_: Exception) {
            false
        }
    }

    fun encode(ctx: Context, boostedSamples: FloatArray, preferCompact: Boolean = false): EncodedAudio {
        val useWifiLossless = !preferCompact && isFastUnmeteredWifi(ctx)
        if (useWifiLossless) {
            try {
                val flac = encodeFlac16kMono(boostedSamples)
                if (flac != null && flac.size > 128) {
                    return EncodedAudio(flac, "audio.flac", "audio/flac", "FLAC")
                }
            } catch (_: Exception) {
            }
            return EncodedAudio(encodeWav16kMono(boostedSamples), "audio.wav", "audio/wav", "WAV")
        }

        // Cellular / Hospital Jio / Rolling micro-chunks: 48 kbps Ogg/Opus (5.3x smaller than WAV)
        try {
            val ogg = encodeOggOpus16kMono(ctx, boostedSamples, OPUS_BATCH_BITRATE)
            if (ogg != null && ogg.size > 128) {
                return EncodedAudio(ogg, "audio.ogg", "audio/ogg", "Opus")
            }
        } catch (_: Exception) {
        }
        // Fallback 1: 100% lossless FLAC (~2.3x smaller than WAV)
        try {
            val flac = encodeFlac16kMono(boostedSamples)
            if (flac != null && flac.size > 128) {
                return EncodedAudio(flac, "audio.flac", "audio/flac", "FLAC")
            }
        } catch (_: Exception) {
        }
        // Fallback 2: Uncompressed WAV
        return EncodedAudio(encodeWav16kMono(boostedSamples), "audio.wav", "audio/wav", "WAV")
    }

    private fun toPcm16Bytes(boosted: FloatArray, leadPad: Int = 1600, tailPad: Int = 1600): ByteArray {
        val totalSamples = leadPad + boosted.size + tailPad
        val pcmBytes = ByteArray(totalSamples * 2)
        val bb = ByteBuffer.wrap(pcmBytes).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until leadPad) bb.putShort(0)
        for (s in boosted) {
            bb.putShort((s.coerceIn(-0.99f, 0.99f) * 32767.0f).toInt().toShort())
        }
        for (i in 0 until tailPad) bb.putShort(0)
        return pcmBytes
    }

    fun encodeWav16kMono(boosted: FloatArray): ByteArray {
        val leadPad = 1600
        val tailPad = 1600
        val totalSamples = leadPad + boosted.size + tailPad
        val dataBytes = totalSamples * 2
        val baos = ByteArrayOutputStream(44 + dataBytes)
        val dos = DataOutputStream(baos)

        fun writeIntLE(v: Int) {
            dos.write(v and 0xFF)
            dos.write((v shr 8) and 0xFF)
            dos.write((v shr 16) and 0xFF)
            dos.write((v shr 24) and 0xFF)
        }

        fun writeShortLE(v: Int) {
            dos.write(v and 0xFF)
            dos.write((v shr 8) and 0xFF)
        }

        dos.writeBytes("RIFF")
        writeIntLE(36 + dataBytes)
        dos.writeBytes("WAVEfmt ")
        writeIntLE(16)
        writeShortLE(1)
        writeShortLE(1)
        writeIntLE(SAMPLE_RATE)
        writeIntLE(SAMPLE_RATE * 2)
        writeShortLE(2)
        writeShortLE(16)
        dos.writeBytes("data")
        writeIntLE(dataBytes)

        for (i in 0 until leadPad) writeShortLE(0)
        for (s in boosted) {
            writeShortLE((s.coerceIn(-0.99f, 0.99f) * 32767.0f).toInt())
        }
        for (i in 0 until tailPad) writeShortLE(0)
        dos.flush()
        return baos.toByteArray()
    }

    private fun encodeFlac16kMono(boosted: FloatArray): ByteArray? {
        val pcmBytes = toPcm16Bytes(boosted)
        val baos = ByteArrayOutputStream(pcmBytes.size / 2)
        var codec: MediaCodec? = null
        try {
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_FLAC, SAMPLE_RATE, 1).apply {
                setInteger(MediaFormat.KEY_FLAC_COMPRESSION_LEVEL, FLAC_COMPRESSION_LEVEL)
                setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            }
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_FLAC)
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()

            val info = MediaCodec.BufferInfo()
            var inputOffset = 0
            var inputDone = false
            var outputDone = false
            var samplesSubmitted = 0L

            val deadlineMs = System.currentTimeMillis() + 3000L
            while (!outputDone && System.currentTimeMillis() < deadlineMs) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(8000L)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)!!
                        inBuf.clear()
                        val remaining = pcmBytes.size - inputOffset
                        if (remaining <= 0) {
                            val ptsUs = (samplesSubmitted * 1_000_000L) / SAMPLE_RATE
                            codec.queueInputBuffer(inIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            val chunk = remaining.coerceAtMost(inBuf.capacity())
                            inBuf.put(pcmBytes, inputOffset, chunk)
                            val ptsUs = (samplesSubmitted * 1_000_000L) / SAMPLE_RATE
                            codec.queueInputBuffer(inIdx, 0, chunk, ptsUs, 0)
                            inputOffset += chunk
                            samplesSubmitted += (chunk / 2)
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(info, 8000L)
                if (outIdx >= 0) {
                    val outBuf = codec.getOutputBuffer(outIdx)
                    if (info.size > 0 && outBuf != null) {
                        outBuf.position(info.offset)
                        outBuf.limit(info.offset + info.size)
                        val tmp = ByteArray(info.size)
                        outBuf.get(tmp)
                        baos.write(tmp)
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        outputDone = true
                    }
                }
            }
            val result = baos.toByteArray()
            val validMagic = result.size > 128 &&
                result[0] == 'f'.code.toByte() &&
                result[1] == 'L'.code.toByte() &&
                result[2] == 'a'.code.toByte() &&
                result[3] == 'C'.code.toByte()
            return if (outputDone && validMagic) result else null
        } finally {
            try { codec?.stop() } catch (_: Exception) {}
            try { codec?.release() } catch (_: Exception) {}
        }
    }

    private fun encodeOggOpus16kMono(ctx: Context, boosted: FloatArray, bitrate: Int): ByteArray? {
        val pcmBytes = toPcm16Bytes(boosted)
        val tmpFile = File.createTempFile("medukti_", ".ogg", ctx.cacheDir)
        var codec: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        try {
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, SAMPLE_RATE, 1).apply {
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            }
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()

            muxer = MediaMuxer(tmpFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG)
            var trackIndex = -1
            val info = MediaCodec.BufferInfo()
            var inputOffset = 0
            var inputDone = false
            var outputDone = false
            var samplesSubmitted = 0L

            val deadlineMs = System.currentTimeMillis() + 3000L
            while (!outputDone && System.currentTimeMillis() < deadlineMs) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(8000L)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)!!
                        inBuf.clear()
                        val remaining = pcmBytes.size - inputOffset
                        if (remaining <= 0) {
                            val ptsUs = (samplesSubmitted * 1_000_000L) / SAMPLE_RATE
                            codec.queueInputBuffer(inIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            val chunk = remaining.coerceAtMost(inBuf.capacity())
                            inBuf.put(pcmBytes, inputOffset, chunk)
                            val ptsUs = (samplesSubmitted * 1_000_000L) / SAMPLE_RATE
                            codec.queueInputBuffer(inIdx, 0, chunk, ptsUs, 0)
                            inputOffset += chunk
                            samplesSubmitted += (chunk / 2)
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(info, 8000L)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        if (!muxerStarted) {
                            trackIndex = muxer.addTrack(codec.outputFormat)
                            muxer.start()
                            muxerStarted = true
                        }
                    }
                    outIdx >= 0 -> {
                        val outBuf = codec.getOutputBuffer(outIdx)
                        val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        if (!isConfig && info.size > 0 && muxerStarted && outBuf != null) {
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            muxer.writeSampleData(trackIndex, outBuf, info)
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                    }
                }
            }
            if (muxerStarted) {
                muxer.stop()
                muxerStarted = false
            }
            muxer.release()
            muxer = null
            codec.stop()
            codec.release()
            codec = null
            if (!outputDone) return null
            val bytes = tmpFile.readBytes()
            val validMagic = bytes.size > 128 &&
                bytes[0] == 'O'.code.toByte() &&
                bytes[1] == 'g'.code.toByte() &&
                bytes[2] == 'g'.code.toByte() &&
                bytes[3] == 'S'.code.toByte()
            return if (validMagic) bytes else null
        } finally {
            try { if (muxerStarted) muxer?.stop() } catch (_: Exception) {}
            try { muxer?.release() } catch (_: Exception) {}
            try { codec?.stop() } catch (_: Exception) {}
            try { codec?.release() } catch (_: Exception) {}
            try { tmpFile.delete() } catch (_: Exception) {}
        }
    }
}

/**
 * Low-latency stateful Opus frame encoder for real-time Deepgram WebSocket streaming (~4 KB/s at 32 kbps!).
 * Emits raw Opus packets compatible with Deepgram's `encoding=opus&sample_rate=16000`.
 */
class LiveOpusEncoder private constructor(
    private val codec: MediaCodec,
    private val sampleRate: Int
) {
    private val info = MediaCodec.BufferInfo()
    private var samplesSubmitted = 0L
    @Volatile private var released = false

    @Synchronized
    fun encodePcm16(pcmBytes: ByteArray, length: Int = pcmBytes.size): List<ByteArray> {
        if (released || length <= 0) return emptyList()
        val packets = ArrayList<ByteArray>(4)
        var offset = 0
        try {
            while (offset < length) {
                val inIdx = codec.dequeueInputBuffer(5000L)
                if (inIdx < 0) break
                val inBuf = codec.getInputBuffer(inIdx) ?: break
                inBuf.clear()
                val chunk = (length - offset).coerceAtMost(inBuf.capacity())
                inBuf.put(pcmBytes, offset, chunk)
                val ptsUs = (samplesSubmitted * 1_000_000L) / sampleRate
                codec.queueInputBuffer(inIdx, 0, chunk, ptsUs, 0)
                offset += chunk
                samplesSubmitted += (chunk / 2)
                drainOutputs(packets)
            }
            drainOutputs(packets)
        } catch (_: Exception) {
        }
        return packets
    }

    private fun drainOutputs(out: MutableList<ByteArray>) {
        var safety = 0
        while (safety++ < 16) {
            val outIdx = codec.dequeueOutputBuffer(info, 0L)
            if (outIdx < 0) break
            val outBuf = codec.getOutputBuffer(outIdx)
            val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
            if (!isConfig && info.size > 0 && outBuf != null) {
                outBuf.position(info.offset)
                outBuf.limit(info.offset + info.size)
                val pkt = ByteArray(info.size)
                outBuf.get(pkt)
                out.add(pkt)
            }
            codec.releaseOutputBuffer(outIdx, false)
        }
    }

    @Synchronized
    fun release() {
        if (released) return
        released = true
        try { codec.stop() } catch (_: Exception) {}
        try { codec.release() } catch (_: Exception) {}
    }

    companion object {
        fun createOrNull(sampleRate: Int = 16000, bitrate: Int = 32000): LiveOpusEncoder? {
            var codec: MediaCodec? = null
            return try {
                val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, sampleRate, 1).apply {
                    setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 8192)
                }
                codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                codec.start()
                LiveOpusEncoder(codec, sampleRate)
            } catch (_: Exception) {
                try { codec?.release() } catch (_: Exception) {}
                null
            }
        }
    }
}
