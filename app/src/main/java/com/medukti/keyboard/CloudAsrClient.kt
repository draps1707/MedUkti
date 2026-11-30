package com.medukti.keyboard

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.text.Normalizer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.sqrt
import kotlin.math.tanh

object CloudAsrClient {

    private const val GROQ_WHISPER_URL = "https://api.groq.com/openai/v1/audio/transcriptions"
    private const val GROQ_CHAT_URL = "https://api.groq.com/openai/v1/chat/completions"
    private const val GROQ_MODELS_URL = "https://api.groq.com/openai/v1/models"

    private const val PRIMARY_STT = "whisper-large-v3"
    private const val FALLBACK_STT = "whisper-large-v3-turbo"
    private const val PRIMARY_LLM = "openai/gpt-oss-120b"
    private const val FALLBACK_LLM = "llama-3.3-70b-versatile"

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
            if (computeRms(samples, pos, frame) >= 0.003f) {
                lastActiveEnd = (pos + frame + 4000).coerceAtMost(samples.size) // keep ~0.25s natural tail
                break
            }
            pos -= frame
        }
        return if (lastActiveEnd < samples.size) samples.copyOf(lastActiveEnd) else samples
    }

    private fun normalizeGain(rawSamples: FloatArray): FloatArray {
        val samples = trimTrailingSilence(rawSamples)
        if (samples.isEmpty()) return samples
        // Measure active-speech RMS across 32ms frames so silence padding never dilutes soft speech
        val frame = 512
        val frameRms = ArrayList<Float>((samples.size / frame) + 1)
        var pos = 0
        while (pos + frame <= samples.size) {
            frameRms.add(computeRms(samples, pos, frame))
            pos += frame
        }
        val activeRms = if (frameRms.isNotEmpty()) {
            frameRms.sort()
            val topStart = (frameRms.size * 7) / 10
            var sum = 0f
            var cnt = 0
            for (i in topStart until frameRms.size) {
                sum += frameRms[i]
                cnt++
            }
            if (cnt > 0) sum / cnt else computeRms(samples)
        } else {
            computeRms(samples)
        }
        if (activeRms < 0.0015f) return samples
        val gain = if (activeRms < 0.10f) (0.10f / activeRms).coerceAtMost(8.0f) else 1.0f
        if (gain <= 1.05f) return samples
        val out = FloatArray(samples.size)
        for (i in samples.indices) {
            val v = samples[i] * gain
            out[i] = if (v > 0.85f || v < -0.85f) {
                (tanh(v.toDouble()) * 0.96).toFloat()
            } else {
                v
            }
        }
        return out
    }

    private fun encodeWav16kMono(samples: FloatArray): ByteArray {
        val boosted = normalizeGain(samples)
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
        writeIntLE(16000)
        writeIntLE(32000)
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
            "Groq: ${e.message?.take(40) ?: "error"}"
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
            "11Labs: ${e.message?.take(40) ?: "error"}"
        }
    }

    private fun buildWhisperPrompt(ctx: Context, isHinglish: Boolean = false): String {
        val universalTerms = if (isHinglish) {
            "Sir, patient ko bukhar, khujli, sujan, saans phoolna, pet dard hai. Budhe mareez ka history of CVA, diabetes, COPD, CKD, cirrhosis, scabies, Norwegian scabies, crusted scabies, Circle of Hebra. Tab., Inj., Cap., SpO2, BP, Ceftriaxone, Levocetirizine, Ivermectin, Permethrin, Metformin, Dapagliflozin, Sitagliptin, Semaglutide, Paracetamol."
        } else {
            "Tab., Inj., Cap., SpO2, BP, CVA, COPD, CKD, Dyspnoea, Oedema, Scabies, Norwegian scabies, Crusted scabies, Circle of Hebra, Ceftriaxone, Levocetirizine, Ivermectin, Permethrin, Piperacillin, Tazobactam, Augmentin, Azithromycin, Empagliflozin, Dapagliflozin, Sitagliptin, Semaglutide, Apixaban, Sacubitril/valsartan, Metformin, Paracetamol."
        }
        val personal = Prefs.getPersonalDict(ctx)
        val customTerms = if (personal.isBlank()) emptyList() else personal.lines()
            .mapNotNull { line ->
                val idx = line.indexOf('=')
                if (idx > 0) line.substring(idx + 1).trim().takeIf { it.isNotEmpty() } else null
            }
            .distinct()
            .take(20)
        val combined = if (customTerms.isEmpty()) universalTerms else "${customTerms.joinToString(", ")}. $universalTerms"
        return combined.take(750)
    }

    private fun callGroqWhisperOnce(ctx: Context, wavBytes: ByteArray, model: String, language: String?): Pair<Int, String> {
        val apiKey = Prefs.getGroqKey(ctx)
        if (apiKey.isBlank()) {
            throw IllegalStateException("Add your free Groq API key in MedUkti")
        }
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
            out.write("Content-Disposition: form-data; name=\"file\"; filename=\"audio.wav\"\r\n".toByteArray())
            out.write("Content-Type: audio/wav\r\n\r\n".toByteArray())
            out.write(wavBytes)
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
        return code to body
    }

    private fun callGroqWhisper(ctx: Context, wavBytes: ByteArray, language: String?): String {
        var (code, body) = callGroqWhisperOnce(ctx, wavBytes, PRIMARY_STT, language)
        if (code == 429 || code in 500..599) {
            val retry = callGroqWhisperOnce(ctx, wavBytes, FALLBACK_STT, language)
            code = retry.first
            body = retry.second
        }
        if (code !in 200..299) {
            throw IllegalStateException("Groq STT error ($code): ${body.take(160)}")
        }
        val root = JSONObject(body)
        val segs = root.optJSONArray("segments")
        if (segs != null && segs.length() > 0) {
            val kept = ArrayList<String>(segs.length())
            for (i in 0 until segs.length()) {
                val seg = segs.optJSONObject(i) ?: continue
                val noSpeech = seg.optDouble("no_speech_prob", 0.0)
                val avgLogProb = seg.optDouble("avg_logprob", 0.0)
                val segText = seg.optString("text", "").trim()
                if (segText.isEmpty() || noSpeech > 0.65 || avgLogProb < -1.25) continue
                val normCur = segText.lowercase().replace(Regex("[^a-z0-9\u0900-\u097F\\s]"), "").trim()
                if (normCur.isEmpty()) continue
                var isDup = false
                for (kIdx in kept.indices) {
                    val normPrev = kept[kIdx].lowercase().replace(Regex("[^a-z0-9\u0900-\u097F\\s]"), "").trim()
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

    private fun callGroqChatOnce(apiKey: String, model: String, sysPrompt: String, rawText: String, reasoningEffort: String = "medium"): Pair<Int, String> {
        val payload = JSONObject().apply {
            put("model", model)
            put("temperature", 0.0)
            if (model.contains("gpt-oss", ignoreCase = true)) {
                put("reasoning_effort", reasoningEffort)
            }
            put("max_tokens", 1536)
            put("messages", JSONArray().apply {
                put(JSONObject().put("role", "system").put("content", sysPrompt))
                put(JSONObject().put("role", "user").put("content", rawText))
            })
        }
        val conn = (URL(GROQ_CHAT_URL).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 7000
            readTimeout = 15000
            doOutput = true
            setRequestProperty("Authorization", "Bearer $apiKey")
            setRequestProperty("Content-Type", "application/json")
        }
        conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
        val code = conn.responseCode
        val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
            ?.bufferedReader()?.readText().orEmpty()
        return code to body
    }

    private fun callGroqPolish(ctx: Context, rawText: String, cursorContext: String = "", isHinglish: Boolean = false, englishPass: String = ""): String {
        val apiKey = Prefs.getGroqKey(ctx)
        if (apiKey.isBlank() || rawText.isBlank()) return rawText
        val wordCount = rawText.trim().split(Regex("\\s+")).count { tok -> tok.any { it.isLetterOrDigit() } }
        if (wordCount < 2 && !isHinglish) return rawText

        val personal = Prefs.getPersonalDict(ctx).trim()
        val combinedForHints = if (englishPass.isNotBlank()) "$rawText $englishPass" else rawText
        val candidates = MedicalNormalizer.findCandidateHints(ctx, combinedForHints)
        val sysPrompt = buildString {
            append("You are an ultra-fast medical & Hinglish transcription polisher for an Indian doctor. ")
            append("Fix punctuation, capitalization, and spelling while keeping spoken 'um' and 'uh' fillers as-is. ")
            append("Always end complete sentences with a period '.' or question mark '?'. Only omit a trailing period if the speaker stopped mid-clause before a preposition or verb (like 'planning to give him' or 'started on'), and use commas between drug/item lists instead of periods. ")
            append("Fix Indian-English clinical history slips (such as 'apparently already' -> 'apparently alright'). ")
            append("Use the full clinical context to repair phonetic homophones, diseases, anatomical eponyms, and Indian/Odia V<->B, Z<->J, P<->F shifts: ")
            append("e.g., Norwegian's cabbage / Cross-States ke beej -> Norwegian scabies / crusted scabies, scabis -> scabies, Circle of Hebra, history of CBA -> history of CVA, ")
            append("oseltamibhir -> Oseltamivir, carbimajol -> Carbimazole, epixabin -> Apixaban, pexofenadine -> Fexofenadine, Ciproheptadine -> Cyproheptadine, libocytogen -> Levocetirizine, acyclovia -> Acyclovir, Sacubitril ablastin -> Sacubitril/valsartan, ")
            append("and OPD Hinglish history words (e.g. Buddha Moses -> budhe mareez, kaha kho ja raha hai -> kahaan khujli ho raha hai, sahiyad -> shayad, ansar -> answer, BP ko sodan sol -> BP ko sudden fall). ")
            append("Strictly spellcheck every clinical/drug/anatomy word and acronym (neprotic -> nephrotic, intracocular -> intraocular, pelor -> pallor, carotid aortri -> carotid artery, Abogrofen -> Ibuprofen, BHD after murmur -> VHD, PSG and -> PSGN), and reassemble comma- or space-split drug names and Hindi-homophone splits (e.g. redni, solan + steroid -> Prednisolone, prima koi near G6PD/malaria -> Primaquine, crate bite -> krait bite, ankle closure glaucoma -> angle-closure glaucoma, digestive Gem -> digestive enzyme). ")
            if (isHinglish && englishPass.isNotBlank()) {
                append("You are given TWO ASR passes of the SAME audio: [Hinglish Pass] captures natural Hindi phrasing, and [English/Medical Pass] captures exact English medical/drug terms. Fuse them into ONE clean natural Hinglish transcript—never duplicate sentences or output labels. ")
            }
            append("Use sentence context so normal English/Hindi words are never wrongly replaced. ")
            if (isHinglish) {
                append("The speaker is speaking natural Hinglish (mixed Hindi and English) with medical terms. Convert any Devanagari/Hindi script into natural Romanized Hinglish and keep English/medical/drug terms in crisp English. ")
            } else {
                append("The speaker is an Indian doctor dictating clinical notes in Indian-accented English with medical and drug terms. ")
            }
            append("If the input is unclear, return it unchanged—never ask for text or reply conversationally. Never output Devanagari, Korean, Japanese, or other foreign scripts. ")
            val ctxTail = cursorContext.replace("\n", " ").replace("\"", "'").trim().takeLast(140)
            if (ctxTail.isNotEmpty()) {
                val midClause = !ctxTail.endsWith(".") && !ctxTail.endsWith("?") && !ctxTail.endsWith("!") && !ctxTail.endsWith("।")
                if (midClause) {
                    append("Preceding text before cursor ended mid-sentence (\"$ctxTail\"); continue naturally with lowercase/commas unless a proper noun or drug name, and NEVER repeat the preceding text. ")
                } else {
                    append("Preceding text already typed before cursor (use ONLY for continuity and spelling; NEVER repeat it): \"$ctxTail\". ")
                }
            }
            if (candidates.isNotEmpty()) {
                append("Candidate Indian formulary/clinical terms that may match this audio: ${candidates.joinToString(", ")}. ")
            }
            if (personal.isNotEmpty()) {
                append("Always apply these exact user overrides: ${personal.replace("\n", "; ")}. ")
            }
            append("Output ONLY the final cleaned text with zero commentary or quotes.")
        }

        val userContent = if (isHinglish && englishPass.isNotBlank() && !englishPass.equals(rawText, ignoreCase = true)) {
            "[Hinglish Pass]: $rawText\n[English/Medical Pass]: $englishPass"
        } else {
            rawText
        }
        var (code, body) = callGroqChatOnce(apiKey, PRIMARY_LLM, sysPrompt, userContent, reasoningEffort = "medium")
        if (code == 429 || code in 500..599) {
            val retry = callGroqChatOnce(apiKey, FALLBACK_LLM, sysPrompt, userContent, reasoningEffort = "low")
            code = retry.first
            body = retry.second
        }
        if (code !in 200..299) return rawText

        val choices = JSONObject(body).optJSONArray("choices") ?: return rawText
        if (choices.length() == 0) return rawText
        val content = choices.getJSONObject(0)
            .optJSONObject("message")
            ?.optString("content", "")
            ?.trim()
            .orEmpty()
        if (content.isBlank()) return rawText
        val low = content.lowercase()
        if (low.startsWith("please provide") ||
            low.startsWith("i'm sorry") ||
            low.startsWith("i cannot") ||
            low.startsWith("here is") ||
            low.startsWith("sure,") ||
            low.contains("transcription you would like") ||
            content.length > rawText.length * 3 + 40
        ) {
            return rawText
        }
        return content
    }

    private fun callGroqPolishOdia(ctx: Context, rawOdia: String): String {
        val apiKey = Prefs.getGroqKey(ctx)
        if (apiKey.isBlank() || rawOdia.isBlank()) return rawOdia
        val wordCount = rawOdia.trim().split(Regex("\\s+")).size
        if (wordCount < 2) return rawOdia
        val sysPrompt = buildString {
            append("You are a gentle Odia (ଓଡ଼ିଆ) transcription polisher for an Indian doctor from Odisha. ")
            append("KEEP the speaker's exact casual conversational Odisha Odia wording and Odia script untouched—NEVER translate Odia into English or formal textbook Odia. ")
            append("ONLY fix missing '।' or '?' punctuation and fix spelling of any embedded English medical/drug terms (like Paracetamol, Ceftriaxone, ECG, investigation). ")
            append("Output ONLY the polished transcript with zero commentary.")
        }
        return try {
            var (code, body) = callGroqChatOnce(apiKey, PRIMARY_LLM, sysPrompt, rawOdia, reasoningEffort = "low")
            if (code == 429 || code in 500..599) {
                val retry = callGroqChatOnce(apiKey, FALLBACK_LLM, sysPrompt, rawOdia, reasoningEffort = "low")
                code = retry.first
                body = retry.second
            }
            if (code !in 200..299) return rawOdia
            val choices = JSONObject(body).optJSONArray("choices") ?: return rawOdia
            if (choices.length() == 0) return rawOdia
            val content = choices.getJSONObject(0).optJSONObject("message")?.optString("content", "")?.trim().orEmpty()
            if (content.isBlank() || content.length > rawOdia.length * 2 + 40) return rawOdia
            val rawHasOdia = rawOdia.any { it in '\u0B00'..'\u0B7F' }
            val outHasOdia = content.any { it in '\u0B00'..'\u0B7F' }
            if (rawHasOdia && !outHasOdia) return rawOdia
            content
        } catch (_: Exception) {
            rawOdia
        }
    }

    private fun transcribeHinglishDualPass(ctx: Context, wavBytes: ByteArray, cursorContext: String): String {
        var autoText = ""
        var enText = ""
        var autoErr: Exception? = null
        val latch = CountDownLatch(2)

        Thread {
            try {
                autoText = callGroqWhisper(ctx, wavBytes, language = "hi")
            } catch (e: Exception) {
                autoErr = e
            } finally {
                latch.countDown()
            }
        }.start()

        Thread {
            try {
                enText = callGroqWhisper(ctx, wavBytes, language = "en")
            } catch (_: Exception) {
                // English helper pass is optional; auto pass can still succeed
            } finally {
                latch.countDown()
            }
        }.start()

        latch.await(12, TimeUnit.SECONDS)

        if (autoText.isBlank() && enText.isBlank()) {
            autoErr?.let { throw it }
            return ""
        }
        val primary = if (autoText.isNotBlank()) autoText else enText
        val secondary = if (autoText.isNotBlank()) enText else ""
        return callGroqPolish(ctx, primary, cursorContext, isHinglish = true, englishPass = secondary)
    }

    private fun callElevenLabsOdia(ctx: Context, wavBytes: ByteArray): String {
        val apiKey = Prefs.getElevenLabsKey(ctx)
        if (apiKey.isBlank()) {
            throw IllegalStateException("Add your ElevenLabs API key in MedUkti")
        }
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
            writeField("model_id", "scribe_v2")
            writeField("language_code", "or")
            out.writeBytes("--$boundary\r\n")
            out.writeBytes("Content-Disposition: form-data; name=\"file\"; filename=\"audio.wav\"\r\n")
            out.writeBytes("Content-Type: audio/wav\r\n\r\n")
            out.write(wavBytes)
            out.writeBytes("\r\n--$boundary--\r\n")
        }
        val code = conn.responseCode
        val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
            ?.bufferedReader()?.readText().orEmpty()
        if (code !in 200..299) {
            throw IllegalStateException("ElevenLabs STT error ($code): ${body.take(160)}")
        }
        return JSONObject(body).optString("text", "").trim()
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

    fun postProcessTranscript(ctx: Context, raw: String, engine: AsrEngineType): String {
        var text = Normalizer.normalize(raw.trim(), Normalizer.Form.NFC)
        val lowCheck = text.lowercase()
        if (lowCheck.startsWith("there is no audio") ||
            lowCheck.startsWith("i'm sorry") ||
            lowCheck.startsWith("i cannot") ||
            lowCheck.contains("please provide the transcription")
        ) return ""
        if (text.isEmpty()) return ""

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
        text = MedicalNormalizer.normalize(ctx, text, engine)

        if (!Prefs.isIndicScriptEngine(engine)) {
            text = text.replace(Regex("[^\\u0000-\\u024F\\s.,?!:;/'\"()\\-+%°]+"), " ")
                .replace(Regex("[ \t]{2,}"), " ").trim()
            if (text.isEmpty()) return ""
            text = capitalizeSentences(text)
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
            if (samples.size < 3200 || computeRms(samples) < 0.002f) return Result.success("")
            val wav = encodeWav16kMono(samples)
            val raw = runWithOneNetworkRetry {
                when (engine) {
                    AsrEngineType.MEDICAL -> {
                        val stt = callGroqWhisper(ctx, wav, language = "en")
                        if (stt.isNotBlank()) callGroqPolish(ctx, stt, cursorContext, isHinglish = false) else ""
                    }
                    AsrEngineType.HINGLISH -> transcribeHinglishDualPass(ctx, wav, cursorContext)
                    AsrEngineType.ODIA -> {
                        val rawOdia = callElevenLabsOdia(ctx, wav)
                        if (rawOdia.isNotBlank()) callGroqPolishOdia(ctx, rawOdia) else ""
                    }
                }
            }
            Result.success(postProcessTranscript(ctx, raw, engine))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}
