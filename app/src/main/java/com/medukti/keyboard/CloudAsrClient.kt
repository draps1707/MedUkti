package com.medukti.keyboard

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import org.json.JSONArray
import org.json.JSONObject
import java.io.DataOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.Normalizer
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.sqrt
import kotlin.math.tanh

object CloudAsrClient {

    private const val GROQ_WHISPER_URL = "https://api.groq.com/openai/v1/audio/transcriptions"
    private const val GROQ_CHAT_URL = "https://api.groq.com/openai/v1/chat/completions"
    private const val GROQ_MODELS_URL = "https://api.groq.com/openai/v1/models"

    private const val STT_V3 = "whisper-large-v3"
    private const val STT_TURBO = "whisper-large-v3-turbo"

    private const val ELEVENLABS_SCRIBE_V3 = "scribe_v3"
    private const val ELEVENLABS_SCRIBE_MEDICAL = "scribe_v2_medical"

    // 3 live free Groq LLM models (300 RPD combined after Dec 14, 2026)
    private val GROQ_LLM_CHAIN = listOf(
        "openai/gpt-oss-120b",
        "openai/gpt-oss-20b",
        "qwen/qwen3.8-27b"
    )

    // Last completed pipeline run tag for quick diagnostics in the History popup (e.g. "DG+W3 -> GPT-120B (1.4s)")
    @Volatile
    var lastPipelineTag: String = ""

    // Dedicated 2-thread daemon pool for parallel Dual-Engine ASR (Deepgram nova-3-medical + Groq Whisper)
    private val dualAsrPool = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "MedUkti-DualASR").apply { isDaemon = true }
    }

    // In-memory rate-limit cooldown map: modelId -> epochMs when cooldown expires
    private val modelCooldownUntil = ConcurrentHashMap<String, Long>()

    private fun isOnCooldown(modelId: String): Boolean {
        val until = modelCooldownUntil[modelId] ?: return false
        if (System.currentTimeMillis() >= until) {
            modelCooldownUntil.remove(modelId)
            return false
        }
        return true
    }

    private fun markRateLimited(modelId: String, retryAfterHeader: String?) {
        val retrySec = retryAfterHeader?.trim()?.toLongOrNull()?.coerceIn(65L, 3600L) ?: 65L
        modelCooldownUntil[modelId] = System.currentTimeMillis() + retrySec * 1000L
    }

    private fun parseDurationSeconds(raw: String?): Long? {
        if (raw.isNullOrBlank()) return null
        val s = raw.trim().lowercase()
        s.toLongOrNull()?.let { return it }
        var total = 0L
        var matched = false
        Regex("""(\d+(?:\.\d+)?)(h|m|s)""").findAll(s).forEach { m ->
            val v = m.groupValues[1].toDoubleOrNull() ?: return@forEach
            matched = true
            total += when (m.groupValues[2]) {
                "h" -> (v * 3600.0).toLong()
                "m" -> (v * 60.0).toLong()
                else -> v.toLong()
            }
        }
        return if (matched) total else null
    }

    /**
     * Proactively marks a Groq model on cooldown when the server reports 0 remaining requests,
     * avoiding a wasted 429 roundtrip on the next dictation.
     */
    private fun updateProactiveCooldown(modelId: String, conn: HttpURLConnection) {
        val remReq = conn.getHeaderField("x-ratelimit-remaining-requests")?.trim()?.toLongOrNull()
        if (remReq != null && remReq <= 0L) {
            val resetSec = parseDurationSeconds(conn.getHeaderField("x-ratelimit-reset-requests"))
                ?.coerceIn(65L, 3600L) ?: 300L
            modelCooldownUntil[modelId] = System.currentTimeMillis() + resetSec * 1000L
        }
    }

    private val EMOJI_MAP = linkedMapOf(
        "laughing emoji" to "😂",
        "smile emoji" to "😊",
        "smiling emoji" to "😊",
        "thumbs up" to "👍",
        "heart emoji" to "❤️",
        "love emoji" to "❤️",
        "namaste emoji" to "🙏",
        "folded hands" to "🙏",
        "sad emoji" to "😢",
        "crying emoji" to "😭",
        "fire emoji" to "🔥",
        "clap emoji" to "👏",
        "ok emoji" to "👌"
    )

    private val NON_SENTENCE_ABBREVS = setOf(
        "tab", "cap", "inj", "syp", "susp", "oint", "dr", "mr", "mrs", "ms", "st", "no", "vs", "fig", "dept", "pt", "approx"
    )

    private val CORE_DEEPGRAM_KEYTERMS = listOf(
        "Ceftriaxone", "Levocetirizine", "Ivermectin", "Permethrin", "Piperacillin",
        "Tazobactam", "Augmentin", "Azithromycin", "Clarithromycin", "Cefixime",
        "Doxycycline", "Meropenem", "Vancomycin", "Pantoprazole", "Rabeprazole",
        "Ondansetron", "Aceclofenac", "Paracetamol", "Serratiopeptidase", "Deflazacort",
        "Prednisolone", "Pregabalin", "Nortriptyline", "Oxymetazoline", "Tranexamic acid",
        "Apixaban", "Enoxaparin", "Clopidogrel", "Atorvastatin", "Metoprolol",
        "Amlodipine", "Telmisartan", "Furosemide", "Spironolactone", "Sacubitril",
        "Empagliflozin", "Dapagliflozin", "Sitagliptin", "Semaglutide", "Metformin",
        "Glimepiride", "Donepezil", "Primaquine", "Drotaverine", "Kiesselbach's plexus",
        "Little's area", "neuropathic pain", "prophylaxis", "atrial fibrillation",
        "Norwegian scabies", "Circle of Hebra", "SpO2", "GFR", "CVA", "COPD", "CKD"
    )

    private val WHISPER_HALLUCINATIONS = listOf(
        Regex("""(?i)\b(?:please\s+)?(?:like,?\s+)?(?:share,?\s+)?(?:and\s+)?subscribe!?\b"""),
        Regex("""(?i)\bthank(?:s|\s+you)\s+for\s+watching!?\b"""),
        Regex("""(?i)\band\s+many\s+more\.?\b"""),
        Regex("""(?i)\bsubtitles\s+by\b[^.]*\.?"""),
        Regex("""(?i)\bamara\.org\b"""),
        Regex("""(?i)\btape[-\s]*system\b"""),
        Regex("""(?i)\btap\s+tape\b"""),
        Regex("""(?i)\bthe\s+current\s+medical\s+diagnosis\s+and\s+treatment\.?"""),
        Regex("""(?i)\bhi\s+guys!?"""),
        Regex("""(?i)\b(?:transcription|transcribed|translation|translated|subtitles|captioned)\s+by\b[^.?!\n]*[.?!]?"""),
        Regex("""(?i)^\s*(?:hello!?\s*){2,}$"""),
        Regex("""(?i)\b(?:aplausos|música|gracias|sous-titres|merci\s+beaucoup)\b[.!?]*""")
    )

    fun isNetworkAvailable(ctx: Context): Boolean {
        return try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (_: Exception) {
            true
        }
    }

    fun computeRms(samples: FloatArray, start: Int = 0, len: Int = samples.size): Float {
        if (len <= 0 || start + len > samples.size) return 0f
        var sumSq = 0.0
        for (i in start until start + len) {
            val s = samples[i].toDouble()
            sumSq += s * s
        }
        return sqrt(sumSq / len).toFloat()
    }

    private fun trimTrailingSilence(samples: FloatArray): FloatArray {
        if (samples.size <= 8000) return samples
        val frame = 512
        var lastActiveEnd = samples.size
        var pos = samples.size - frame
        while (pos >= 4000) {
            if (computeRms(samples, pos, frame) >= 0.001f) {
                lastActiveEnd = (pos + frame + 4000).coerceAtMost(samples.size)
                break
            }
            pos -= frame
        }
        return if (lastActiveEnd < samples.size) samples.copyOf(lastActiveEnd) else samples
    }

    private fun measureActiveRms(samples: FloatArray): Float {
        val frame = 512
        val frameRms = ArrayList<Float>((samples.size / frame) + 1)
        var pos = 0
        while (pos + frame <= samples.size) {
            frameRms.add(computeRms(samples, pos, frame))
            pos += frame
        }
        if (frameRms.isEmpty()) return computeRms(samples)
        frameRms.sort()
        val topStart = (frameRms.size * 7) / 10
        var sum = 0f
        var cnt = 0
        for (i in topStart until frameRms.size) {
            sum += frameRms[i]
            cnt++
        }
        return if (cnt > 0) sum / cnt else computeRms(samples)
    }

    private fun normalizeGain(rawSamples: FloatArray): FloatArray {
        val trimmed = trimTrailingSilence(rawSamples)
        if (trimmed.isEmpty()) return trimmed
        var activeRms = measureActiveRms(trimmed)
        if (activeRms < 0.0008f) return trimmed

        // Only apply 80 Hz DC/table-rumble filter on genuinely quiet/far-field chunks; close-up speech stays untouched
        val src = if (activeRms < 0.030f) {
            val filtered = FloatArray(trimmed.size)
            var prevX = 0f
            var prevY = 0f
            val alpha = 0.968f
            for (i in trimmed.indices) {
                val x = trimmed[i]
                val y = alpha * (prevY + x - prevX)
                prevX = x
                prevY = y
                filtered[i] = y
            }
            activeRms = measureActiveRms(filtered)
            if (activeRms < 0.0008f) return trimmed
            filtered
        } else {
            trimmed
        }

        val maxGain = if (activeRms < 0.030f) 10.0f else 8.0f
        val gain = if (activeRms < 0.10f) (0.10f / activeRms).coerceAtMost(maxGain) else 1.0f
        if (gain <= 1.05f) return src
        val out = FloatArray(src.size)
        for (i in src.indices) {
            val v = src[i] * gain
            out[i] = if (v > 0.85f || v < -0.85f) {
                (tanh(v.toDouble()) * 0.96).toFloat()
            } else {
                v
            }
        }
        return out
    }

    fun testGroqKey(apiKey: String): String {
        if (apiKey.isBlank()) return "Groq: missing"
        return try {
            val conn = (URL(GROQ_MODELS_URL).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 6000
                readTimeout = 6000
                setRequestProperty("Authorization", "Bearer ${apiKey.trim()}")
            }
            val code = conn.responseCode
            if (code in 200..299) "Groq: ✓ OK" else "Groq: HTTP $code"
        } catch (e: Exception) {
            "Groq: ${e.message?.take(36) ?: "error"}"
        }
    }

    fun testDeepgramKey(apiKey: String): String {
        if (apiKey.isBlank()) return "Deepgram: missing"
        return try {
            val conn = (URL("https://api.deepgram.com/v1/projects").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 6000
                readTimeout = 6000
                setRequestProperty("Authorization", "Token ${apiKey.trim()}")
            }
            val code = conn.responseCode
            if (code in 200..299) "Deepgram: ✓ OK" else "Deepgram: HTTP $code"
        } catch (e: Exception) {
            "Deepgram: ${e.message?.take(36) ?: "error"}"
        }
    }

    fun testElevenLabsKey(apiKey: String): String {
        if (apiKey.isBlank()) return "11Labs: missing"
        return try {
            val conn = (URL("https://api.elevenlabs.io/v1/user").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 6000
                readTimeout = 6000
                setRequestProperty("xi-api-key", apiKey.trim())
            }
            val code = conn.responseCode
            if (code in 200..299) "11Labs: ✓ OK" else "11Labs: HTTP $code"
        } catch (e: Exception) {
            "11Labs: ${e.message?.take(36) ?: "error"}"
        }
    }

    private fun extractPersonalTerms(ctx: Context, limit: Int): List<String> {
        val personal = Prefs.getPersonalDict(ctx)
        if (personal.isBlank()) return emptyList()
        return personal.lines()
            .mapNotNull { line ->
                val idx = line.indexOf('=')
                if (idx > 0) line.substring(idx + 1).trim().takeIf { it.isNotEmpty() && it.length <= 40 } else null
            }
            .distinct()
            .take(limit)
    }

    private fun buildWhisperPrompt(ctx: Context, isHinglish: Boolean = false): String {
        val customTerms = extractPersonalTerms(ctx, if (isHinglish) 10 else 20)
        return if (isHinglish) {
            // Keep Hinglish prompt genuinely Hindi-first so Whisper never drifts into translating Hindi to English
            val base = "Haan theek hai, main abhi ward round ke baad baat karta hoon. Patient ko bukhar, khujli, sujan, saans phoolna, pet dard aur kamzori hai. Budhe mareez ko CVA, diabetes, COPD, CKD ya scabies ki history hai. Tab., Inj., Cap., SpO2, BP, Ceftriaxone, Levocetirizine, Ivermectin, Permethrin, Metformin, Paracetamol."
            if (customTerms.isEmpty()) base else "$base ${customTerms.joinToString(", ")}."
        } else {
            val base = "Tab., Inj., Cap., SpO2, BP, CVA, COPD, CKD, Dyspnoea, Oedema, Scabies, Norwegian scabies, Crusted scabies, Circle of Hebra, Ceftriaxone, Levocetirizine, Ivermectin, Permethrin, Piperacillin, Tazobactam, Augmentin, Azithromycin, Empagliflozin, Dapagliflozin, Sitagliptin, Semaglutide, Apixaban, Sacubitril/valsartan, Metformin, Paracetamol."
            if (customTerms.isEmpty()) base else "${customTerms.joinToString(", ")}. $base"
        }.take(750)
    }

    private fun parseWhisperVerboseJson(body: String): String {
        val root = JSONObject(body)
        val segs = root.optJSONArray("segments")
        if (segs != null && segs.length() > 0) {
            val kept = ArrayList<String>(segs.length())
            for (i in 0 until segs.length()) {
                val seg = segs.optJSONObject(i) ?: continue
                val noSpeech = seg.optDouble("no_speech_prob", 0.0)
                val avgLogProb = seg.optDouble("avg_logprob", 0.0)
                val segText = seg.optString("text", "").trim()
                if (segText.isEmpty() || noSpeech > 0.80 || avgLogProb < -1.85) continue
                val normCur = segText.lowercase().replace(Regex("[^a-z0-9\\u0900-\\u097F\\s]"), "").trim()
                if (normCur.isEmpty()) continue
                var isDup = false
                for (kIdx in kept.indices) {
                    val normPrev = kept[kIdx].lowercase().replace(Regex("[^a-z0-9\\u0900-\\u097F\\s]"), "").trim()
                    if (normCur == normPrev || (normCur.length >= 16 && normPrev.contains(normCur))) {
                        isDup = true
                        break
                    }
                    if (kIdx == kept.lastIndex && normPrev.length >= 16 && normCur.contains(normPrev)) {
                        kept[kIdx] = segText
                        isDup = true
                        break
                    }
                }
                if (isDup) continue
                kept.add(segText)
            }
            return kept.joinToString(" ").trim()
        }
        return root.optString("text", "").trim()
    }

    private fun callGroqWhisperModel(ctx: Context, audio: EncodedAudio, model: String, language: String?): String? {
        val apiKey = Prefs.getGroqKey(ctx)
        if (apiKey.isBlank() || isOnCooldown(model)) return null

        val boundary = "----MedUktiBoundary${System.currentTimeMillis()}"
        val conn = (URL(GROQ_WHISPER_URL).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 7000
            readTimeout = 20000
            doOutput = true
            setRequestProperty("Authorization", "Bearer $apiKey")
            setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        }
        conn.outputStream.use { out ->
            fun writeField(name: String, value: String) {
                out.write("--$boundary\r\n".toByteArray())
                out.write("Content-Disposition: form-data; name=\"$name\"\r\n\r\n".toByteArray())
                out.write(value.toByteArray(Charsets.UTF_8))
                out.write("\r\n".toByteArray())
            }
            out.write("--$boundary\r\n".toByteArray())
            out.write("Content-Disposition: form-data; name=\"file\"; filename=\"${audio.filename}\"\r\n".toByteArray())
            out.write("Content-Type: ${audio.mimeType}\r\n\r\n".toByteArray())
            out.write(audio.bytes)
            out.write("\r\n".toByteArray())

            writeField("model", model)
            if (language != null) writeField("language", language)
            writeField("response_format", "verbose_json")
            writeField("temperature", "0")
            writeField("prompt", buildWhisperPrompt(ctx, isHinglish = (language == "hi")))
            out.write("--$boundary--\r\n".toByteArray())
        }
        val code = conn.responseCode
        val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
            ?.bufferedReader()?.readText().orEmpty()
        if (code == 429) {
            markRateLimited(model, conn.getHeaderField("Retry-After"))
            return null
        }
        if (code !in 200..299) return null
        updateProactiveCooldown(model, conn)
        return parseWhisperVerboseJson(body)
    }

    internal fun buildDeepgramKeytermQuery(ctx: Context): String {
        val merged = LinkedHashSet<String>()
        extractPersonalTerms(ctx, 15).forEach { term ->
            val clean = term.replace(Regex("[^A-Za-z0-9\\s\\-/]"), "").trim()
            if (clean.length in 2..32) merged.add(clean)
        }
        for (t in CORE_DEEPGRAM_KEYTERMS) {
            if (merged.size >= 65) break
            merged.add(t)
        }
        if (merged.isEmpty()) return ""
        val sb = StringBuilder()
        for (term in merged) {
            sb.append("&keyterm=").append(URLEncoder.encode(term, "UTF-8").replace("+", "%20"))
        }
        return sb.toString()
    }

    private fun executeDeepgramRequest(apiKey: String, endpoint: String, audio: EncodedAudio): Pair<Int, String> {
        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 8000
            readTimeout = 20000
            doOutput = true
            setRequestProperty("Authorization", "Token $apiKey")
            setRequestProperty("Content-Type", audio.mimeType)
        }
        conn.outputStream.use { it.write(audio.bytes) }
        val code = conn.responseCode
        val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
            ?.bufferedReader()?.readText().orEmpty()
        return code to body
    }

    private fun callDeepgramStt(ctx: Context, audio: EncodedAudio, engine: AsrEngineType): String? {
        val apiKey = Prefs.getDeepgramKey(ctx)
        if (apiKey.isBlank()) return null

        val baseEndpoint = when (engine) {
            AsrEngineType.MEDICAL -> "https://api.deepgram.com/v1/listen?model=nova-3-medical&language=en-IN&smart_format=true&punctuate=true&numerals=true"
            AsrEngineType.HINGLISH -> "https://api.deepgram.com/v1/listen?model=nova-3-medical&language=multi&smart_format=true&punctuate=true&numerals=true"
            AsrEngineType.ODIA -> "https://api.deepgram.com/v1/listen?model=nova-3&language=or&smart_format=true&punctuate=true"
        }
        val hintQuery = if (engine == AsrEngineType.HINGLISH) "&language_hint=hi&language_hint=en" else ""
        val keytermQuery = if (engine != AsrEngineType.ODIA) buildDeepgramKeytermQuery(ctx) else ""
        var (code, body) = executeDeepgramRequest(apiKey, baseEndpoint + hintQuery + keytermQuery, audio)
        if (code == 400 && (hintQuery.isNotEmpty() || keytermQuery.isNotEmpty())) {
            val retry = executeDeepgramRequest(apiKey, baseEndpoint + keytermQuery, audio)
            code = retry.first
            body = retry.second
        }
        if (code == 400 && keytermQuery.isNotEmpty()) {
            val retry = executeDeepgramRequest(apiKey, baseEndpoint, audio)
            code = retry.first
            body = retry.second
        }
        if (code !in 200..299) return null
        val root = JSONObject(body)
        val channels = root.optJSONObject("results")?.optJSONArray("channels") ?: return ""
        if (channels.length() == 0) return ""
        val alts = channels.getJSONObject(0).optJSONArray("alternatives") ?: return ""
        if (alts.length() == 0) return ""
        return alts.getJSONObject(0).optString("transcript", "").trim()
    }

    private fun executeElevenLabsRequest(
        apiKey: String,
        audio: EncodedAudio,
        modelId: String,
        languageCode: String?,
        secondaryLanguageCodes: List<String>
    ): Pair<Int, String> {
        val boundary = "----MedUkti11Labs${System.currentTimeMillis()}"
        val url = URL("https://api.elevenlabs.io/v1/speech-to-text")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 10000
            readTimeout = 20000
            doOutput = true
            setRequestProperty("xi-api-key", apiKey)
            setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        }
        DataOutputStream(conn.outputStream).use { out ->
            fun writeField(name: String, value: String) {
                out.writeBytes("--$boundary\r\n")
                out.writeBytes("Content-Disposition: form-data; name=\"$name\"\r\n\r\n")
                out.write(value.toByteArray(Charsets.UTF_8))
                out.writeBytes("\r\n")
            }
            writeField("model_id", modelId)
            writeField("tag_audio_events", "false")
            writeField("timestamps_granularity", "none")
            writeField("num_speakers", "1")
            if (languageCode != null) writeField("language_code", languageCode)
            if (modelId == ELEVENLABS_SCRIBE_V3) {
                writeField("numbers_format", "digits")
                for (sec in secondaryLanguageCodes) {
                    writeField("secondary_language_codes", sec)
                }
            }
            out.writeBytes("--$boundary\r\n")
            out.writeBytes("Content-Disposition: form-data; name=\"file\"; filename=\"${audio.filename}\"\r\n")
            out.writeBytes("Content-Type: ${audio.mimeType}\r\n\r\n")
            out.write(audio.bytes)
            out.writeBytes("\r\n--$boundary--\r\n")
        }
        val code = conn.responseCode
        val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
            ?.bufferedReader()?.readText().orEmpty()
        return code to body
    }

    private fun callElevenLabsStt(
        ctx: Context,
        audio: EncodedAudio,
        modelId: String,
        languageCode: String?,
        secondaryLanguageCodes: List<String> = emptyList()
    ): String {
        val apiKey = Prefs.getElevenLabsKey(ctx)
        if (apiKey.isBlank()) {
            throw IllegalStateException("Add your ElevenLabs API key in MedUkti")
        }
        var (code, body) = executeElevenLabsRequest(apiKey, audio, modelId, languageCode, secondaryLanguageCodes)
        if (code == 422 && secondaryLanguageCodes.isNotEmpty()) {
            val retry = executeElevenLabsRequest(apiKey, audio, modelId, languageCode, emptyList())
            code = retry.first
            body = retry.second
        }
        if (code !in 200..299) {
            throw IllegalStateException("ElevenLabs STT error ($code): ${body.take(160)}")
        }
        return JSONObject(body).optString("text", "").trim()
    }

    private fun callGroqChatOnce(
        apiKey: String,
        model: String,
        sysPrompt: String,
        userContent: String,
        includeReasoningEffort: Boolean = true
    ): Pair<Int, String> {
        val payload = JSONObject().apply {
            put("model", model)
            put("temperature", 0.0)
            if (includeReasoningEffort) {
                if (model.contains("gpt-oss", ignoreCase = true)) {
                    put("reasoning_effort", "low")
                } else if (model.contains("qwen", ignoreCase = true)) {
                    put("reasoning_effort", "none")
                }
            }
            put("max_completion_tokens", 4096)
            put("messages", JSONArray().apply {
                put(JSONObject().put("role", "system").put("content", sysPrompt))
                put(JSONObject().put("role", "user").put("content", userContent))
            })
        }
        val conn = (URL(GROQ_CHAT_URL).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 8000
            readTimeout = 25000
            doOutput = true
            setRequestProperty("Authorization", "Bearer $apiKey")
            setRequestProperty("Content-Type", "application/json")
        }
        conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
        val code = conn.responseCode
        val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
            ?.bufferedReader()?.readText().orEmpty()
        if (code == 400 && includeReasoningEffort) {
            return callGroqChatOnce(apiKey, model, sysPrompt, userContent, includeReasoningEffort = false)
        }
        if (code == 429) {
            markRateLimited(model, conn.getHeaderField("Retry-After"))
        } else if (code in 200..299) {
            updateProactiveCooldown(model, conn)
        }
        return code to body
    }

    /**
     * Highlight-to-Edit & Smart Voice Rewrite: transforms user-selected text according
     * to a spoken instruction (e.g. "make this polite", "format as SOAP note", "translate to Odia").
     */
    fun rewriteSelectedText(ctx: Context, selectedText: String, instruction: String): Result<String> {
        val apiKey = Prefs.getGroqKey(ctx)
        if (apiKey.isBlank()) {
            return Result.failure(IllegalStateException("Add your Groq API key in MedUkti for voice rewrite"))
        }
        val sysPrompt = "You are a precise text editor and clinical writing assistant for an Indian doctor. " +
            "Apply the user's spoken instruction to the provided selected text. " +
            "Preserve all clinical facts, dosages, and numbers accurately unless asked to change them. " +
            "Output ONLY the final rewritten text with zero preamble, commentary, markdown fences, or surrounding quotes."
        val userContent = "Instruction: $instruction\n\nSelected text:\n$selectedText"
        for (model in GROQ_LLM_CHAIN) {
            if (isOnCooldown(model)) continue
            try {
                val (code, body) = callGroqChatOnce(apiKey, model, sysPrompt, userContent)
                if (code !in 200..299) continue
                val choices = JSONObject(body).optJSONArray("choices") ?: continue
                if (choices.length() == 0) continue
                val content = choices.getJSONObject(0)
                    .optJSONObject("message")
                    ?.optString("content", "")
                    ?.replace(Regex("(?s)<think>.*?</think>"), "")
                    ?.trim()
                    .orEmpty()
                if (content.isNotBlank()) return Result.success(content)
            } catch (_: Exception) {
                continue
            }
        }
        return Result.failure(IllegalStateException("Groq busy — could not rewrite selected text"))
    }

    private fun shortModelLabel(modelId: String): String = when {
        modelId.contains("120b", ignoreCase = true) -> "GPT-120B"
        modelId.contains("20b", ignoreCase = true) -> "GPT-20B"
        modelId.contains("qwen", ignoreCase = true) -> "Qwen-27B"
        else -> modelId.substringAfterLast('/')
    }

    private fun callGroqPolish(
        ctx: Context,
        rawText: String,
        isHinglish: Boolean = false,
        secondaryRawText: String? = null,
        topicContext: String = ""
    ): Pair<String, String> {
        val apiKey = Prefs.getGroqKey(ctx)
        if (apiKey.isBlank() || rawText.isBlank()) return rawText to "RAW"
        val hasDual = !secondaryRawText.isNullOrBlank() &&
            !secondaryRawText.trim().equals(rawText.trim(), ignoreCase = true)
        val wordCount = rawText.trim().split(Regex("\\s+")).count { tok -> tok.any { it.isLetterOrDigit() } }
        if (wordCount < 2 && !isHinglish && !hasDual) return rawText to "RAW"

        val personal = Prefs.getPersonalDict(ctx).trim()
        val combinedForHints = if (hasDual) "$rawText $secondaryRawText" else rawText
        val candidates = MedicalNormalizer.findCandidateHints(ctx, combinedForHints)
        val cleanTopic = topicContext.trim().takeLast(180).replace('"', '\'')

        val sysPrompt = buildString {
            if (isHinglish) {
                append("STRICT RULE #1: NEVER translate Hindi words into English. ")
                append("Your ONLY job for Hindi speech is to transliterate Devanagari/Hindi script into natural Romanized Hinglish while preserving EVERY Hindi word as Hindi in Latin letters (Example: 'मैं अभी घर जा रहा हूँ, patient को Ceftriaxone दे देना' -> 'Main abhi ghar ja raha hoon, patient ko Ceftriaxone de dena.'). ")
                append("Keep English/medical/drug terms in crisp English. ")
            } else {
                append("You are an ultra-fast medical transcription polisher for an Indian doctor dictating clinical notes in Indian-accented English with medical and drug terms. ")
            }
            if (hasDual) {
                append("DUAL-ASR FUSION: You are given TWO transcripts of the exact same spoken audio — Transcript A (Medical ASR, stronger on drug/anatomy/clinical terms) and Transcript B (General/Hindi ASR, stronger on natural conversational/Hindi phrasing). ")
                append("Reconcile them into ONE accurate, faithful transcript: pick the true medical/drug/anatomy spelling whenever either heard it accurately, preserve every spoken clause once without duplicating sentences, and never invent unstated words. ")
            }
            append("Fix punctuation, capitalization, and spelling while keeping spoken 'um' and 'uh' fillers as-is. ")
            append("Always end complete sentences with a period '.' or question mark '?'. Only omit a trailing period if the speaker stopped mid-clause before a preposition or verb (like 'planning to give him' or 'started on'), and use commas between drug/item lists instead of periods. ")
            append("Fix Indian-English clinical history slips (such as 'apparently already' -> 'apparently alright'). ")
            append("Use the full clinical context to repair phonetic homophones, diseases, anatomical eponyms, and Indian/Odia V<->B, Z<->J, P<->F shifts: ")
            append("e.g., Norwegian's cabbage / Cross-States ke beej -> Norwegian scabies / crusted scabies, scabis -> scabies, Circle of Hebra, history of CBA -> history of CVA, ")
            append("oseltamibhir -> Oseltamivir, carbimajol -> Carbimazole, epixabin -> Apixaban, pexofenadine -> Fexofenadine, Ciproheptadine -> Cyproheptadine, libocytogen -> Levocetirizine, acyclovia -> Acyclovir, Sacubitril ablastin -> Sacubitril/valsartan, ")
            append("and OPD Hinglish history words (e.g. Buddha Moses -> budhe mareez, kaha kho ja raha hai -> kahaan khujli ho raha hai, sahiyad -> shayad, ansar -> answer, BP ko sodan sol -> BP ko sudden fall). ")
            append("Strictly spellcheck every clinical/drug/anatomy word and acronym (neprotic -> nephrotic, intracocular -> intraocular, pelor -> pallor, aatri/aortri -> artery, Abogrofen -> Ibuprofen, BHD after murmur -> VHD, PSG and -> PSGN, Gfr -> GFR, C5T1 -> C5-T1), and reassemble phonetically garbled or split drugs, anatomy, and diagnoses using clinical context (e.g. Littles area / block plexus -> Little's area / Kiesselbach's plexus, Ciclopenic / serous obstetrics -> Aceclofenac / Serratiopeptidase, Deflazocut -> Deflazacort, Divoropsic parn / Trigavulin -> neuropathic pain / Pregabalin, Pentobrasoline / pento brajula -> Pantoprazole, Apik saban / profile axis -> Apixaban / prophylaxis, redni solan -> Prednisolone, prima koi -> Primaquine, crate bite -> krait bite, ankle closure glaucoma -> angle-closure glaucoma, Dantrolin -> Dantrolene, Rotavirin -> Drotaverine, Pemetrexed disodium). ")
            append("Eliminate accidental non-English/non-Hindi language leaks from multilingual ASR (e.g., Spanish 'idioma' -> 'edema') and repair nonsensical literal homophones using bedside clinical context (e.g., 'blender' -> 'blunder', 'peel' / 'D-PAL' in pallor context -> 'pale' / 'deep pale', 'Orbac' -> 'Aur baaki'), while never altering valid English/Hindi words that already fit the sentence. ")
            if (cleanTopic.isNotEmpty()) {
                append("Prior sentence context (READ-ONLY for medical disambiguation — NEVER repeat, include, or rewrite any part of it in your output): '$cleanTopic'. ")
            }
            append("If the input is unclear, return it unchanged—never ask for text or reply conversationally. Never output Devanagari, Korean, Japanese, or other foreign scripts. ")
            if (candidates.isNotEmpty()) {
                append("Candidate Indian formulary/clinical terms that may match this audio: ${candidates.joinToString(", ")}. ")
            }
            if (personal.isNotEmpty()) {
                append("Always apply these exact user overrides: ${personal.replace("\n", "; ")}. ")
            }
            append("Output ONLY the final cleaned text with zero commentary or quotes.")
        }

        val userPayload = if (hasDual) {
            "Transcript A (Medical ASR): $rawText\n\nTranscript B (Hindi/General ASR): ${secondaryRawText!!.trim()}"
        } else {
            rawText
        }
        val refLen = maxOf(rawText.length, secondaryRawText?.length ?: 0)

        for (model in GROQ_LLM_CHAIN) {
            if (isOnCooldown(model)) continue
            try {
                val (code, body) = callGroqChatOnce(apiKey, model, sysPrompt, userPayload)
                if (code !in 200..299) continue
                val choices = JSONObject(body).optJSONArray("choices") ?: continue
                if (choices.length() == 0) continue
                val content = choices.getJSONObject(0)
                    .optJSONObject("message")
                    ?.optString("content", "")
                    ?.replace(Regex("(?s)<think>.*?</think>"), "")
                    ?.trim()
                    .orEmpty()
                if (content.isBlank()) continue
                val low = content.lowercase()
                if (low.startsWith("please provide") ||
                    low.startsWith("i'm sorry") ||
                    low.startsWith("i cannot") ||
                    low.startsWith("here is") ||
                    low.startsWith("sure,") ||
                    low.contains("transcription you would like") ||
                    content.length > refLen * 3 + 40
                ) {
                    return rawText to "RAW(guard)"
                }
                return content to shortModelLabel(model)
            } catch (_: Exception) {
                continue
            }
        }
        return rawText to "RAW(LLM fail)"
    }

    private fun runDualStt(
        ctx: Context,
        audio: EncodedAudio,
        engine: AsrEngineType,
        whisperLang: String
    ): Triple<String?, String?, String> {
        val hasDg = Prefs.getDeepgramKey(ctx).isNotBlank()
        val hasGroq = Prefs.getGroqKey(ctx).isNotBlank() &&
            (!isOnCooldown(STT_V3) || !isOnCooldown(STT_TURBO))

        if (hasDg && hasGroq) {
            val dgFuture = dualAsrPool.submit(Callable {
                try { callDeepgramStt(ctx, audio, engine)?.trim()?.takeIf { it.isNotEmpty() } } catch (_: Exception) { null }
            })
            val wFuture = dualAsrPool.submit(Callable {
                try {
                    (callGroqWhisperModel(ctx, audio, STT_V3, language = whisperLang)
                        ?: callGroqWhisperModel(ctx, audio, STT_TURBO, language = whisperLang))
                        ?.trim()?.takeIf { it.isNotEmpty() }
                } catch (_: Exception) { null }
            })
            // Wait for the first non-null result, then give the second engine at most 3.5 s to join consensus
            val hardDeadline = System.currentTimeMillis() + 20_000L
            var graceDeadline = hardDeadline
            var dgDone = false
            var wDone = false
            var dgText: String? = null
            var wText: String? = null

            while (System.currentTimeMillis() < graceDeadline && (!dgDone || !wDone)) {
                if (!dgDone && dgFuture.isDone) {
                    dgDone = true
                    dgText = try { dgFuture.get() } catch (_: Exception) { null }
                    if (dgText != null && !wDone) {
                        graceDeadline = minOf(hardDeadline, System.currentTimeMillis() + 1800L)
                    }
                }
                if (!wDone && wFuture.isDone) {
                    wDone = true
                    wText = try { wFuture.get() } catch (_: Exception) { null }
                    if (wText != null && !dgDone) {
                        graceDeadline = minOf(hardDeadline, System.currentTimeMillis() + 1800L)
                    }
                }
                if (!dgDone || !wDone) {
                    try { Thread.sleep(40L) } catch (_: InterruptedException) { break }
                }
            }
            if (!dgDone) dgFuture.cancel(true)
            if (!wDone) wFuture.cancel(true)
            return when {
                dgText != null && wText != null -> Triple(dgText, wText, "DG+W3")
                dgText != null -> Triple(dgText, null, "DG")
                wText != null -> Triple(wText, null, "W3")
                else -> Triple(null, null, "NONE")
            }
        }

        val dgOnly = if (hasDg) {
            try { callDeepgramStt(ctx, audio, engine)?.trim()?.takeIf { it.isNotEmpty() } } catch (_: Exception) { null }
        } else null
        if (dgOnly != null) return Triple(dgOnly, null, "DG")

        val wOnly = if (hasGroq) {
            try {
                (callGroqWhisperModel(ctx, audio, STT_V3, language = whisperLang)
                    ?: callGroqWhisperModel(ctx, audio, STT_TURBO, language = whisperLang))
                    ?.trim()?.takeIf { it.isNotEmpty() }
            } catch (_: Exception) { null }
        } else null
        if (wOnly != null) return Triple(wOnly, null, "W3")

        return Triple(null, null, "NONE")
    }

    private fun transcribeMedicalCascade(ctx: Context, audio: EncodedAudio, topicContext: String): Pair<String, Boolean> {
        val t0 = System.currentTimeMillis()
        var (primary, secondary, sttTag) = runDualStt(ctx, audio, AsrEngineType.MEDICAL, whisperLang = "en")
        if (primary == null) {
            if (Prefs.getElevenLabsKey(ctx).isNotBlank()) {
                primary = callElevenLabsStt(ctx, audio, modelId = ELEVENLABS_SCRIBE_MEDICAL, languageCode = "en")
                sttTag = "11L-Med"
            } else {
                throw IllegalStateException("Add Deepgram or Groq API key in MedUkti")
            }
        }
        if (primary.isBlank()) return "" to false
        Prefs.matchVoiceMacro(ctx, primary)?.let {
            lastPipelineTag = "Macro (0ms)"
            return it to true
        }
        val (polished, llmTag) = callGroqPolish(ctx, primary, isHinglish = false, secondaryRawText = secondary, topicContext = topicContext)
        val sec = String.format("%.1fs", (System.currentTimeMillis() - t0) / 1000.0)
        lastPipelineTag = "$sttTag -> $llmTag ($sec)"
        return polished to !llmTag.startsWith("RAW")
    }

    private fun transcribeHinglishCascade(ctx: Context, audio: EncodedAudio, topicContext: String): Pair<String, Boolean> {
        val t0 = System.currentTimeMillis()
        // Parallel Dual-Engine Consensus: Deepgram nova-3-medical (multi+hi/en) + Groq Whisper (hi) -> Groq LLM fusion & Romanization
        var (primary, secondary, sttTag) = runDualStt(ctx, audio, AsrEngineType.HINGLISH, whisperLang = "hi")
        if (primary == null) {
            if (Prefs.getElevenLabsKey(ctx).isNotBlank()) {
                primary = callElevenLabsStt(
                    ctx,
                    audio,
                    modelId = ELEVENLABS_SCRIBE_V3,
                    languageCode = "hi",
                    secondaryLanguageCodes = listOf("en")
                )
                sttTag = "11L-v3"
            } else {
                throw IllegalStateException("Add Deepgram or Groq API key in MedUkti")
            }
        }
        if (primary.isBlank()) return "" to false
        Prefs.matchVoiceMacro(ctx, primary)?.let {
            lastPipelineTag = "Macro (0ms)"
            return it to true
        }
        val (polished, llmTag) = callGroqPolish(ctx, primary, isHinglish = true, secondaryRawText = secondary, topicContext = topicContext)
        val sec = String.format("%.1fs", (System.currentTimeMillis() - t0) / 1000.0)
        lastPipelineTag = "$sttTag -> $llmTag ($sec)"
        return polished to !llmTag.startsWith("RAW")
    }

    /**
     * Polishes a finalized Live Stream utterance through Groq LLM (for Medical/Hinglish)
     * before applying postProcessTranscript, so Live Stream gets the exact same clinical accuracy as batch mode.
     */
    fun polishLiveFinal(ctx: Context, rawFinal: String, engine: AsrEngineType, topicContext: String = ""): String {
        val t0 = System.currentTimeMillis()
        val trimmed = rawFinal.trim()
        if (trimmed.isEmpty()) return ""
        Prefs.matchVoiceMacro(ctx, trimmed)?.let {
            lastPipelineTag = "Macro (0ms)"
            return Normalizer.normalize(it, Normalizer.Form.NFC)
        }
        val (polished, llmTag) = when (engine) {
            AsrEngineType.MEDICAL -> callGroqPolish(ctx, trimmed, isHinglish = false, topicContext = topicContext)
            AsrEngineType.HINGLISH -> callGroqPolish(ctx, trimmed, isHinglish = true, topicContext = topicContext)
            AsrEngineType.ODIA -> trimmed to "Live"
        }
        val sec = String.format("%.1fs", (System.currentTimeMillis() - t0) / 1000.0)
        lastPipelineTag = "Live-DG -> $llmTag ($sec)"
        val llmOk = engine != AsrEngineType.ODIA && !llmTag.startsWith("RAW")
        return postProcessTranscript(ctx, polished, engine, llmPolished = llmOk)
    }

    private fun transcribeOdiaCascade(ctx: Context, audio: EncodedAudio): String {
        val t0 = System.currentTimeMillis()
        // ElevenLabs Scribe v3 primary (with English secondary hint for clinical terms) -> Deepgram Nova-3 native Odia -> Groq Whisper
        if (Prefs.getElevenLabsKey(ctx).isNotBlank()) {
            try {
                val res = callElevenLabsStt(
                    ctx,
                    audio,
                    modelId = ELEVENLABS_SCRIBE_V3,
                    languageCode = "or",
                    secondaryLanguageCodes = listOf("en")
                )
                lastPipelineTag = String.format("11L-v3 Odia (%.1fs)", (System.currentTimeMillis() - t0) / 1000.0)
                return res
            } catch (e: Exception) {
                val dg = callDeepgramStt(ctx, audio, AsrEngineType.ODIA)
                if (dg != null) {
                    lastPipelineTag = String.format("DG-Odia (%.1fs)", (System.currentTimeMillis() - t0) / 1000.0)
                    return dg
                }
                val w = callGroqWhisperModel(ctx, audio, STT_V3, language = null)
                    ?: callGroqWhisperModel(ctx, audio, STT_TURBO, language = null)
                if (w != null) {
                    lastPipelineTag = String.format("W3-Odia (%.1fs)", (System.currentTimeMillis() - t0) / 1000.0)
                    return w
                }
                throw e
            }
        }
        val dg = callDeepgramStt(ctx, audio, AsrEngineType.ODIA)
        if (dg != null) {
            lastPipelineTag = String.format("DG-Odia (%.1fs)", (System.currentTimeMillis() - t0) / 1000.0)
            return dg
        }
        val w = callGroqWhisperModel(ctx, audio, STT_V3, language = null)
            ?: callGroqWhisperModel(ctx, audio, STT_TURBO, language = null)
            ?: throw IllegalStateException("Add your ElevenLabs or Deepgram API key in MedUkti")
        lastPipelineTag = String.format("W3-Odia (%.1fs)", (System.currentTimeMillis() - t0) / 1000.0)
        return w
    }

    private fun capitalizeSentences(input: String): String {
        if (input.isEmpty()) return input
        val sb = StringBuilder(input.length)
        var capNext = true
        for (i in input.indices) {
            val ch = input[i]
            if (capNext && ch in 'a'..'z') {
                sb.append(ch.uppercaseChar())
                capNext = false
            } else {
                sb.append(ch)
                if (ch == '?' || ch == '!' || ch == '\n') {
                    capNext = true
                } else if (ch == '.') {
                    val wordBefore = input.substring(0, i).takeLastWhile { it.isLetter() }.lowercase()
                    capNext = wordBefore !in NON_SENTENCE_ABBREVS
                } else if (!ch.isWhitespace()) {
                    capNext = false
                }
            }
        }
        return sb.toString()
    }

    fun postProcessTranscript(ctx: Context, raw: String, engine: AsrEngineType, llmPolished: Boolean = false): String {
        var text = Normalizer.normalize(raw.trim(), Normalizer.Form.NFC)
        val lowCheck = text.lowercase()
        if (lowCheck.startsWith("there is no audio") ||
            lowCheck.startsWith("i'm sorry") ||
            lowCheck.startsWith("i cannot") ||
            lowCheck.contains("please provide the transcription")
        ) return ""
        if (text.isEmpty()) return ""

        // Check local voice macro expansion (0 ms)
        Prefs.matchVoiceMacro(ctx, text)?.let { return Normalizer.normalize(it, Normalizer.Form.NFC) }

        if (Prefs.isIndicScriptEngine(engine)) {
            text = text.replace(" |", "।").replace("|", "।")
            if (text.any { it in '\u00C0'..'\u024F' }) {
                text = text.replace(Regex("\\b[A-Za-z\u00C0-\u024F]*[\u00C0-\u024F][A-Za-z\u00C0-\u024F]*\\b"), " ")
                    .replace(Regex("[ \t]{2,}"), " ").trim()
            }
        } else {
            for (rx in WHISPER_HALLUCINATIONS) {
                text = text.replace(rx, " ")
            }
            text = text.replace(Regex("[ \t]{2,}"), " ").trim()
            if (text.isEmpty() || text.all { !it.isLetterOrDigit() }) return ""
        }

        text = text
            .replace(Regex("<[a-z]{2,3}>", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("\\[[^\\]]*\\]?"), " ")
            .replace(Regex("\\{[^}]*\\}?"), " ")
            .replace(Regex("\\s*[\\]\\}]\\s*"), " ")

        val fullStopChar = if (Prefs.isIndicScriptEngine(engine)) "।" else "."
        text = text
            .replace(Regex("\\s*\\b(?:new|next) paragraph\\b\\s*", RegexOption.IGNORE_CASE), "\n\n")
            .replace(Regex("\\s*\\b(?:new|next) line\\b\\s*", RegexOption.IGNORE_CASE), "\n")
            .replace(Regex("\\s*\\b(?:bullet point|next point)\\b\\s*", RegexOption.IGNORE_CASE), "\n• ")
            .replace(Regex("\\s*\\b(?:full stop|purna chheda)\\b[.!]*", RegexOption.IGNORE_CASE), fullStopChar)
            .replace(Regex("\\s*\\bquestion mark\\b[.?]*", RegexOption.IGNORE_CASE), "?")
            .replace(Regex("\\s*\\bcomma\\b,*", RegexOption.IGNORE_CASE), ",")

        for ((phrase, emoji) in EMOJI_MAP) {
            text = text.replace(Regex("\\b${Regex.escape(phrase)}\\b", RegexOption.IGNORE_CASE), emoji)
        }

        text = text.replace(Regex("(?i)\\bapparently\\s+already\\b"), "apparently alright")
        text = MedicalNormalizer.normalize(ctx, text, engine, llmPolished = llmPolished)

        if (!Prefs.isIndicScriptEngine(engine)) {
            val latinOnly = text.replace(Regex("[^\\u0000-\\u024F\\s.,?!:;/'\"()\\-+%°|]+"), " ")
                .replace(Regex("[ \t]{2,}"), " ").trim()
            if (latinOnly.isEmpty()) {
                // If all 3 Groq LLMs were exhausted on Hinglish and Whisper returned Devanagari, preserve it instead of returning blank
                if (engine == AsrEngineType.HINGLISH && text.any { it in '\u0900'..'\u097F' }) {
                    return Normalizer.normalize(text.trim(), Normalizer.Form.NFC)
                }
                return ""
            }
            text = capitalizeSentences(latinOnly)
        }

        val dictRaw = Prefs.getPersonalDict(ctx)
        if (dictRaw.isNotBlank()) {
            for (line in dictRaw.lines()) {
                val idx = line.indexOf('=')
                if (idx > 0) {
                    val wrong = line.substring(0, idx).trim()
                    val right = line.substring(idx + 1).trim()
                    if (wrong.isNotEmpty() && right.isNotEmpty()) {
                        text = text.replace(Regex(Regex.escape(wrong), RegexOption.IGNORE_CASE), Regex.escapeReplacement(right))
                    }
                }
            }
        }

        var out = text.replace(Regex("\\s+([.,?!।])"), "$1")
            .replace(Regex(",{2,}"), ",")
            .replace(Regex("\\.,|,\\."), ".")
            .replace(Regex("([?!])[.,]+"), "$1")
            .replace(Regex("[.,]+([?!])"), "$1")
            .replace(Regex("[ \\t]{2,}"), " ")
            .let { if (it.all { ch -> ch == '\n' }) it else it.trim() }
        if (Prefs.isIndicScriptEngine(engine) && out.isNotEmpty() && out.last() !in listOf('।', '.', '?', '!')) {
            val tailTokens = out.split(Regex("\\s+")).takeLast(3)
                .map { it.trim(',', ';', ':', '"', '\'') }
            val odiaQ = setOf("କ'ଣ", "କଣ", "କି", "କାହିଁକି", "କେମିତି", "କେବେ", "କେଉଁ", "କଉଠି", "କିପରି")
            if (tailTokens.any { it in odiaQ }) {
                out += "?"
            }
        }
        return Normalizer.normalize(out, Normalizer.Form.NFC)
    }

    private inline fun <T> runWithOneNetworkRetry(block: () -> T): T {
        return try {
            block()
        } catch (_: IOException) {
            try { Thread.sleep(700L) } catch (_: InterruptedException) {}
            block()
        }
    }

    fun transcribeFinal(ctx: Context, engine: AsrEngineType, samples: FloatArray, cursorContext: String = ""): Result<String> {
        return try {
            if (samples.size < 3200 || computeRms(samples) < 0.0008f) return Result.success("")
            val boosted = normalizeGain(samples)
            val audio = AudioEncoder.encode(ctx, boosted)
            val (raw, llmOk) = runWithOneNetworkRetry {
                when (engine) {
                    AsrEngineType.MEDICAL -> transcribeMedicalCascade(ctx, audio, cursorContext)
                    AsrEngineType.HINGLISH -> transcribeHinglishCascade(ctx, audio, cursorContext)
                    AsrEngineType.ODIA -> transcribeOdiaCascade(ctx, audio) to false
                }
            }
            Result.success(postProcessTranscript(ctx, raw, engine, llmPolished = llmOk))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}
