package com.medukti.keyboard

import android.content.Context
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Optional real-time WebSocket streaming client backed by Deepgram Nova-3 / Nova-3 Medical.
 * Streams 16 kHz 16-bit mono PCM frames live and emits interim (<300 ms) and final transcripts.
 */
class LiveStreamClient(
    private val ctx: Context,
    private val engine: AsrEngineType,
    private val onInterim: (String) -> Unit,
    private val onFinal: (String) -> Unit,
    private val onError: (String) -> Unit
) {
    private var webSocket: WebSocket? = null
    private val isOpen = AtomicBoolean(false)
    private val isClosed = AtomicBoolean(false)

    fun connect(): Boolean {
        val apiKey = Prefs.getDeepgramKey(ctx)
        if (apiKey.isBlank()) return false

        val base = when (engine) {
            AsrEngineType.MEDICAL -> "wss://api.deepgram.com/v1/listen?model=nova-3-medical&language=en-IN"
            AsrEngineType.HINGLISH -> "wss://api.deepgram.com/v1/listen?model=nova-3-medical&language=multi&language_hint=hi&language_hint=en"
            AsrEngineType.ODIA -> "wss://api.deepgram.com/v1/listen?model=nova-3&language=or"
        }
        val keyterms = if (engine != AsrEngineType.ODIA) CloudAsrClient.buildDeepgramKeytermQuery(ctx) else ""
        val url = "$base&encoding=linear16&sample_rate=16000&channels=1&interim_results=true&smart_format=true&punctuate=true&numerals=true&endpointing=350$keyterms"

        val req = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Token $apiKey")
            .build()

        webSocket = sharedClient.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                isOpen.set(true)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    val root = JSONObject(text)
                    val channel = root.optJSONObject("channel") ?: return
                    val alts = channel.optJSONArray("alternatives") ?: return
                    if (alts.length() == 0) return
                    val transcript = alts.getJSONObject(0).optString("transcript", "").trim()
                    if (transcript.isEmpty()) return
                    val isFinal = root.optBoolean("is_final", false)
                    if (isFinal) {
                        onFinal(transcript)
                    } else {
                        onInterim(transcript)
                    }
                } catch (_: Exception) {
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                isOpen.set(false)
                if (!isClosed.getAndSet(true)) {
                    onError(t.message ?: "Live stream disconnected")
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                isOpen.set(false)
                isClosed.set(true)
            }
        })
        return true
    }

    fun sendPcm16(samples: FloatArray, count: Int) {
        val ws = webSocket ?: return
        if (isClosed.get() || count <= 0) return
        val bytes = ByteArray(count * 2)
        var j = 0
        for (i in 0 until count) {
            val v = (samples[i].coerceIn(-0.99f, 0.99f) * 32767.0f).toInt()
            bytes[j++] = (v and 0xFF).toByte()
            bytes[j++] = ((v shr 8) and 0xFF).toByte()
        }
        ws.send(bytes.toByteString(0, bytes.size))
    }

    fun finishAndClose() {
        if (isClosed.getAndSet(true)) return
        isOpen.set(false)
        val ws = webSocket
        webSocket = null
        if (ws == null) return
        try {
            // Send CloseStream and give Deepgram up to 1.5 s to flush final words before force-closing
            ws.send("""{"type":"CloseStream"}""")
            Thread({
                try {
                    Thread.sleep(1500L)
                    ws.close(1000, "done")
                } catch (_: Exception) {
                }
            }, "MedUkti-LiveClose").apply { isDaemon = true }.start()
        } catch (_: Exception) {
            try { ws.close(1000, "done") } catch (_: Exception) {}
        }
    }

    companion object {
        private val sharedClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(6, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.SECONDS)
                .pingInterval(15, TimeUnit.SECONDS)
                .build()
        }
    }
}
