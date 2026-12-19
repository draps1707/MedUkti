package com.medukti.keyboard

import android.content.Context
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * MedUkti v11.1.0 Pipelined Deepgram Nova-3 Medical WebSocket client.
 * - On cellular / Jio: streams 32 kbps raw Opus frames (~4 KB/s!) with an automatic
 *   self-verification guard: if >2s of Opus audio produces 0 transcript, it disables Opus WS
 *   for the session and switches cleanly to 16 kHz linear16 PCM (zero silent-failure trap!).
 * - On fast unmetered Wi-Fi: streams 16 kHz linear16 PCM (zero codec latency).
 * - Uses FIFO UtteranceCollectors + {"type":"Finalize"} so consecutive sentences never mix
 *   and the WebSocket stays warm across pauses; sends {"type":"KeepAlive"} during silence.
 */
class LiveStreamClient(
    private val ctx: Context,
    val engine: AsrEngineType,
    private val preferOpus: Boolean,
    private val onInterim: ((String) -> Unit)? = null,
    private val onError: ((String) -> Unit)? = null
) {
    class FinalizeHandle internal constructor(
        private val segments: MutableList<String>,
        private val latch: CountDownLatch,
        private val lock: Any,
        private val wasOpus: Boolean,
        private val sentFrames: Int,
        private val onSilentOpusFailure: () -> Unit,
        private val onTimeoutCleanup: () -> Unit
    ) {
        fun awaitTranscript(timeoutMs: Long = 1500L): String {
            val completed = try {
                latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                false
            }
            val result = synchronized(lock) {
                if (!completed) {
                    onTimeoutCleanup()
                }
                segments.joinToString(" ").trim()
            }
            // Self-verifying Opus guard: if >2.0s of Opus frames yielded zero text, disable Opus WS for session
            if (wasOpus && sentFrames >= 60 && result.isEmpty()) {
                onSilentOpusFailure()
            }
            return result
        }
    }

    private class PendingFinalize(
        val segments: MutableList<String>,
        val latch: CountDownLatch
    )

    @Volatile private var webSocket: WebSocket? = null
    @Volatile private var opusEncoder: LiveOpusEncoder? = null
    private val isOpen = AtomicBoolean(false)
    private val isClosed = AtomicBoolean(false)
    private val receivedAnyMessage = AtomicBoolean(false)
    private val framesSentInUtterance = AtomicInteger(0)
    @Volatile var isOpusActive: Boolean = false
        private set

    private val stateLock = Any()
    private var currentSegments = ArrayList<String>()
    private val pendingFinalizes = ArrayDeque<PendingFinalize>()
    private var lastKeepAliveMs = 0L

    fun isConnected(): Boolean = isOpen.get() && !isClosed.get()

    /** True while WebSocket is connecting OR open (prevents killing an in-flight Jio handshake). */
    fun isAlive(): Boolean = !isClosed.get() && webSocket != null

    fun codecTag(): String = if (isOpusActive) "Opus" else "PCM"

    fun connect(): Boolean {
        val apiKey = Prefs.getDeepgramKey(ctx)
        if (apiKey.isBlank()) return false

        val encoder = if (preferOpus && sessionOpusAllowed.get()) {
            LiveOpusEncoder.createOrNull(sampleRate = 16000, bitrate = 32000)
        } else null
        opusEncoder = encoder
        isOpusActive = (encoder != null)

        val useBareFallback = sessionWsUsePlainNova3.get()
        val base = when (engine) {
            AsrEngineType.MEDICAL -> "wss://api.deepgram.com/v1/listen?model=nova-3-medical&language=en-IN"
            AsrEngineType.HINGLISH -> if (useBareFallback) {
                "wss://api.deepgram.com/v1/listen?model=nova-3&language=multi"
            } else {
                "wss://api.deepgram.com/v1/listen?model=nova-3-medical&language=multi"
            }
            AsrEngineType.ODIA -> "wss://api.deepgram.com/v1/listen?model=nova-3&language=or"
        }
        val encParam = if (isOpusActive) "opus" else "linear16"
        val keyterms = if (engine != AsrEngineType.ODIA && !sessionWsSkipKeyterms.get()) {
            CloudAsrClient.buildDeepgramKeytermQuery(ctx)
        } else ""
        // smart_format=true already enables punctuation; omit numerals=true & language_hint to prevent HTTP 400 on multi
        val url = "$base&encoding=$encParam&sample_rate=16000&channels=1&interim_results=true&smart_format=true&endpointing=600$keyterms"

        val req = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Token $apiKey")
            .build()

        webSocket = sharedClient.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                isOpen.set(true)
                CloudAsrClient.lastDeepgramError = ""
                lastKeepAliveMs = System.currentTimeMillis()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                receivedAnyMessage.set(true)
                try {
                    val root = JSONObject(text)
                    val fromFinalize = root.optBoolean("from_finalize", false)
                    val isFinal = root.optBoolean("is_final", false)
                    val channel = root.optJSONObject("channel")
                    val alts = channel?.optJSONArray("alternatives")
                    val transcript = if (alts != null && alts.length() > 0) {
                        alts.getJSONObject(0).optString("transcript", "").trim()
                    } else ""

                    if (isFinal || fromFinalize) {
                        synchronized(stateLock) {
                            val target = pendingFinalizes.peekFirst()
                            if (transcript.isNotEmpty()) {
                                if (target != null) {
                                    target.segments.add(transcript)
                                } else {
                                    currentSegments.add(transcript)
                                    // Show cumulative finalized clause inline while user keeps speaking
                                    onInterim?.invoke(currentSegments.joinToString(" "))
                                }
                            }
                            if (fromFinalize && target != null) {
                                pendingFinalizes.pollFirst()
                                target.latch.countDown()
                            }
                        }
                    } else if (transcript.isNotEmpty()) {
                        val preview = synchronized(stateLock) {
                            if (currentSegments.isEmpty()) transcript
                            else "${currentSegments.joinToString(" ")} $transcript"
                        }
                        onInterim?.invoke(preview)
                    }
                } catch (_: Exception) {
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                isOpen.set(false)
                val code = response?.code ?: 0
                if (code > 0) {
                    CloudAsrClient.lastDeepgramError = "WS$code"
                }
                if (!receivedAnyMessage.get() && (code == 400 || code == 404 || code == 422)) {
                    if (isOpusActive) {
                        sessionOpusAllowed.set(false)
                    } else if (!sessionWsSkipKeyterms.get()) {
                        sessionWsSkipKeyterms.set(true)
                    } else if (engine == AsrEngineType.HINGLISH) {
                        sessionWsUsePlainNova3.set(true)
                    }
                }
                releaseAllPending()
                if (!isClosed.getAndSet(true)) {
                    onError?.invoke(t.message ?: "Stream disconnected")
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                isOpen.set(false)
                isClosed.set(true)
                releaseAllPending()
            }
        })
        return true
    }

    private fun releaseAllPending() {
        synchronized(stateLock) {
            while (pendingFinalizes.isNotEmpty()) {
                pendingFinalizes.pollFirst()?.latch?.countDown()
            }
        }
    }

    fun sendPcm16(samples: FloatArray, count: Int) {
        val ws = webSocket ?: return
        if (isClosed.get() || count <= 0) return
        framesSentInUtterance.incrementAndGet()
        val pcmBytes = ByteArray(count * 2)
        var j = 0
        for (i in 0 until count) {
            val v = (samples[i].coerceIn(-0.99f, 0.99f) * 32767.0f).toInt()
            pcmBytes[j++] = (v and 0xFF).toByte()
            pcmBytes[j++] = ((v shr 8) and 0xFF).toByte()
        }
        val enc = opusEncoder
        if (enc != null) {
            val packets = enc.encodePcm16(pcmBytes, pcmBytes.size)
            for (pkt in packets) {
                if (pkt.isNotEmpty()) {
                    ws.send(pkt.toByteString(0, pkt.size))
                }
            }
        } else {
            ws.send(pcmBytes.toByteString(0, pcmBytes.size))
        }
        lastKeepAliveMs = System.currentTimeMillis()
    }

    fun maybeSendKeepAlive() {
        val ws = webSocket ?: return
        if (isClosed.get() || !isOpen.get()) return
        val now = System.currentTimeMillis()
        if (now - lastKeepAliveMs >= 4000L) {
            lastKeepAliveMs = now
            try {
                ws.send("""{"type":"KeepAlive"}""")
            } catch (_: Exception) {
            }
        }
    }

    fun requestFinalizeHandle(): FinalizeHandle {
        val latch = CountDownLatch(1)
        val sent = framesSentInUtterance.getAndSet(0)
        val snapshot: MutableList<String>
        var pendingEntry: PendingFinalize? = null
        synchronized(stateLock) {
            snapshot = currentSegments
            currentSegments = ArrayList()
            val ws = webSocket
            if (ws != null && !isClosed.get()) {
                // Flush the final ~20-32 ms buffered inside LiveOpusEncoder before Finalize (prevents clipped last syllable on instant Stop)
                val enc = opusEncoder
                if (enc != null) {
                    try {
                        val padPackets = enc.encodePcm16(ByteArray(1024), 1024)
                        for (pkt in padPackets) {
                            if (pkt.isNotEmpty()) ws.send(pkt.toByteString(0, pkt.size))
                        }
                    } catch (_: Exception) {
                    }
                }
                val entry = PendingFinalize(snapshot, latch)
                pendingEntry = entry
                pendingFinalizes.addLast(entry)
                try {
                    ws.send("""{"type":"Finalize"}""")
                } catch (_: Exception) {
                    pendingFinalizes.remove(entry)
                    pendingEntry = null
                    latch.countDown()
                }
            } else {
                latch.countDown()
            }
        }
        return FinalizeHandle(
            segments = snapshot,
            latch = latch,
            lock = stateLock,
            wasOpus = isOpusActive,
            sentFrames = sent,
            onSilentOpusFailure = {
                sessionOpusAllowed.set(false)
                finishAndClose()
            },
            onTimeoutCleanup = {
                pendingEntry?.let { pendingFinalizes.remove(it) }
            }
        )
    }

    fun finishAndClose() {
        if (isClosed.getAndSet(true)) return
        isOpen.set(false)
        val ws = webSocket
        webSocket = null
        val enc = opusEncoder
        opusEncoder = null
        try { enc?.release() } catch (_: Exception) {}
        if (ws == null) {
            releaseAllPending()
            return
        }
        try {
            ws.send("""{"type":"CloseStream"}""")
            Thread({
                try {
                    Thread.sleep(1400L)
                    releaseAllPending()
                    ws.close(1000, "done")
                } catch (_: Exception) {
                }
            }, "MedUkti-LiveClose").apply { isDaemon = true }.start()
        } catch (_: Exception) {
            releaseAllPending()
            try { ws.close(1000, "done") } catch (_: Exception) {}
        }
    }

    companion object {
        private val sessionOpusAllowed = AtomicBoolean(true)
        private val sessionWsSkipKeyterms = AtomicBoolean(false)
        private val sessionWsUsePlainNova3 = AtomicBoolean(false)

        private val sharedClient: OkHttpClient by lazy {
            CloudAsrClient.httpClient.newBuilder()
                .connectTimeout(6, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.SECONDS)
                .pingInterval(15, TimeUnit.SECONDS)
                .build()
        }
    }
}
