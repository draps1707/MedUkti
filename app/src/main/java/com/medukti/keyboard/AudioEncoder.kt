package com.medukti.keyboard

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

data class EncodedAudio(
    val bytes: ByteArray,
    val filename: String,
    val mimeType: String
)

/**
 * Encodes normalized 16 kHz mono PCM speech into either:
 *  - Hardware AAC-LC (.m4a, ~32 kbps = 8x smaller than WAV) for clips >= 2.0 s
 *    to slash upload latency on weak indoor hospital 4G/5G signal;
 *  - Uncompressed 16-bit WAV for ultra-short clips (< 2.0 s) or as an automatic
 *    zero-fail fallback if MediaCodec is unavailable.
 */
object AudioEncoder {

    private const val SAMPLE_RATE = 16000
    private const val AAC_BITRATE = 96000 // High-clarity 96 kbps AAC-LC only for marathon >45 s clips
    private const val MIN_SAMPLES_FOR_AAC = 720000 // 45.0 seconds — keep normal dictations 100% lossless WAV

    fun encode(ctx: Context, boostedSamples: FloatArray): EncodedAudio {
        if (boostedSamples.size >= MIN_SAMPLES_FOR_AAC) {
            try {
                val m4a = encodeAacM4a(ctx, boostedSamples)
                if (m4a != null && m4a.size > 256) {
                    return EncodedAudio(m4a, "audio.m4a", "audio/mp4")
                }
            } catch (_: Exception) {
                // Silent fallback to WAV below
            }
        }
        return EncodedAudio(encodeWav16kMono(boostedSamples), "audio.wav", "audio/wav")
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

    private fun encodeAacM4a(ctx: Context, boosted: FloatArray): ByteArray? {
        val leadPad = 1600
        val tailPad = 1600
        val totalSamples = leadPad + boosted.size + tailPad
        val pcmBytes = ByteArray(totalSamples * 2)
        val bb = ByteBuffer.wrap(pcmBytes).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until leadPad) bb.putShort(0)
        for (s in boosted) {
            bb.putShort((s.coerceIn(-0.99f, 0.99f) * 32767.0f).toInt().toShort())
        }
        for (i in 0 until tailPad) bb.putShort(0)

        val tmpFile = File.createTempFile("medukti_", ".m4a", ctx.cacheDir)
        var codec: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        try {
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, 1).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, AAC_BITRATE)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            }
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()

            muxer = MediaMuxer(tmpFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            var trackIndex = -1
            val info = MediaCodec.BufferInfo()
            var inputOffset = 0
            var inputDone = false
            var outputDone = false
            var samplesSubmitted = 0L

            val deadlineMs = System.currentTimeMillis() + 3000L
            while (!outputDone && System.currentTimeMillis() < deadlineMs) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10000L)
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

                val outIdx = codec.dequeueOutputBuffer(info, 10000L)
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
            return if (outputDone) tmpFile.readBytes() else null
        } finally {
            try { if (muxerStarted) muxer?.stop() } catch (_: Exception) {}
            try { muxer?.release() } catch (_: Exception) {}
            try { codec?.stop() } catch (_: Exception) {}
            try { codec?.release() } catch (_: Exception) {}
            try { tmpFile.delete() } catch (_: Exception) {}
        }
    }
}
