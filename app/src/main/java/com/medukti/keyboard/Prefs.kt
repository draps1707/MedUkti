package com.medukti.keyboard

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

enum class AsrEngineType(val label: String, val badge: String) {
    ODIA("ଓ — Odia (Scribe v3 + Deepgram Backup)", "ଓ"),
    MEDICAL("🩺 — Medical / English (Dual-Engine: Deepgram Medical + Groq)", "🩺"),
    HINGLISH("हin — Hinglish + Medical (Dual-Engine: Deepgram Medical + Groq)", "हin"),
}

object Prefs {
    private const val FILE = "medukti_prefs"
    private const val KEY_ENGINE = "asr_engine"
    private const val KEY_GROQ_KEY = "groq_api_key"
    private const val KEY_DEEPGRAM_KEY = "deepgram_api_key"
    private const val KEY_ELEVENLABS_KEY = "elevenlabs_api_key"
    private const val KEY_AUTO_LISTEN = "auto_listen_ime"
    private const val KEY_USE_BT_MIC = "use_bt_headset_mic"
    private const val KEY_PER_APP_MODE = "per_app_mode_memory"
    private const val KEY_LIVE_STREAM = "live_stream_mode"
    private const val KEY_APP_ENGINE_MAP = "app_engine_map_v1"
    private const val KEY_PERSONAL_DICT = "personal_dictionary"
    private const val KEY_VOICE_MACROS = "voice_macros_v1"
    private const val KEY_DICTATION_HISTORY = "dictation_history_v1"

    private const val DEFAULT_VOICE_MACROS =
        "normal exam = CVS: S1 S2 heard, no murmur. RS: B/L NVBS, no added sounds. P/A: Soft, non-tender, no organomegaly. CNS: Conscious, oriented, no focal neurological deficit.\n" +
        "vitals = Temp: Afebrile | PR: /min | BP: / mmHg | RR: /min | SpO2: % on RA | GRBS: mg/dL\n" +
        "discharge advice = Plenty of oral fluids and adequate rest. Review in OPD after 5 days or earlier SOS if red-flag symptoms appear."

    private fun parseEngine(raw: String?): AsrEngineType = when (raw) {
        "ODIA", "GEMINI_ODIA" -> AsrEngineType.ODIA
        "HINGLISH", "GROQ_HINGLISH" -> AsrEngineType.HINGLISH
        else -> AsrEngineType.MEDICAL
    }

    fun getEngine(ctx: Context): AsrEngineType {
        val raw = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .getString(KEY_ENGINE, AsrEngineType.MEDICAL.name)
        return parseEngine(raw)
    }

    fun isOdiaEngine(e: AsrEngineType): Boolean = e == AsrEngineType.ODIA

    fun isIndicScriptEngine(e: AsrEngineType): Boolean = e == AsrEngineType.ODIA

    fun setEngine(ctx: Context, engine: AsrEngineType) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putString(KEY_ENGINE, engine.name)
            .apply()
    }

    fun isPerAppMode(ctx: Context): Boolean =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(KEY_PER_APP_MODE, true)

    fun setPerAppMode(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_PER_APP_MODE, enabled)
            .apply()
    }

    fun getAppEngine(ctx: Context, packageName: String?): AsrEngineType? {
        if (packageName.isNullOrBlank()) return null
        val raw = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .getString(KEY_APP_ENGINE_MAP, null) ?: return null
        return try {
            val obj = JSONObject(raw)
            if (obj.has(packageName)) parseEngine(obj.optString(packageName)) else null
        } catch (_: Exception) {
            null
        }
    }

    fun setAppEngine(ctx: Context, packageName: String?, engine: AsrEngineType) {
        if (packageName.isNullOrBlank()) return
        val prefs = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        val obj = try {
            JSONObject(prefs.getString(KEY_APP_ENGINE_MAP, "{}") ?: "{}")
        } catch (_: Exception) {
            JSONObject()
        }
        obj.put(packageName, engine.name)
        // Keep map compact (cap at 60 apps)
        if (obj.length() > 60) {
            val firstKey = obj.keys().next()
            if (firstKey != packageName) obj.remove(firstKey)
        }
        prefs.edit().putString(KEY_APP_ENGINE_MAP, obj.toString()).apply()
    }

    fun isLiveStream(ctx: Context): Boolean =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(KEY_LIVE_STREAM, false)

    fun setLiveStream(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_LIVE_STREAM, enabled)
            .apply()
    }

    fun getGroqKey(ctx: Context): String =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(KEY_GROQ_KEY, "") ?: ""

    fun setGroqKey(ctx: Context, value: String) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putString(KEY_GROQ_KEY, value.trim())
            .apply()
    }

    fun getDeepgramKey(ctx: Context): String =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(KEY_DEEPGRAM_KEY, "") ?: ""

    fun setDeepgramKey(ctx: Context, value: String) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putString(KEY_DEEPGRAM_KEY, value.trim())
            .apply()
    }

    fun getElevenLabsKey(ctx: Context): String =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(KEY_ELEVENLABS_KEY, "") ?: ""

    fun setElevenLabsKey(ctx: Context, value: String) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putString(KEY_ELEVENLABS_KEY, value.trim())
            .apply()
    }

    fun getVoiceMacros(ctx: Context): String {
        val prefs = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        return if (prefs.contains(KEY_VOICE_MACROS)) {
            prefs.getString(KEY_VOICE_MACROS, "") ?: ""
        } else {
            DEFAULT_VOICE_MACROS
        }
    }

    fun setVoiceMacros(ctx: Context, raw: String) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putString(KEY_VOICE_MACROS, raw.trim())
            .apply()
    }

    fun matchVoiceMacro(ctx: Context, spoken: String): String? {
        val normSpoken = spoken.trim().lowercase()
            .replace(Regex("^(?:insert|macro|expand)\\s+"), "")
            .trimEnd('.', ',', '!', '?')
            .trim()
        if (normSpoken.isEmpty()) return null
        val raw = getVoiceMacros(ctx)
        if (raw.isBlank()) return null
        for (line in raw.lines()) {
            val idx = line.indexOf('=')
            if (idx > 0) {
                val trigger = line.substring(0, idx).trim().lowercase()
                val expansion = line.substring(idx + 1).trim()
                if (trigger.isNotEmpty() && expansion.isNotEmpty() && normSpoken == trigger) {
                    return expansion.replace("\\n", "\n")
                }
            }
        }
        return null
    }

    fun exportAllBundle(ctx: Context): String {
        val obj = JSONObject()
        obj.put("groq", getGroqKey(ctx))
        obj.put("deepgram", getDeepgramKey(ctx))
        obj.put("elevenlabs", getElevenLabsKey(ctx))
        obj.put("fixes", getPersonalDict(ctx))
        obj.put("macros", getVoiceMacros(ctx))
        return obj.toString()
    }

    fun importAllBundle(ctx: Context, rawJson: String): Boolean {
        return try {
            val obj = JSONObject(rawJson.trim())
            val g = obj.optString("groq", "").trim()
            val d = obj.optString("deepgram", "").trim()
            val e = obj.optString("elevenlabs", "").trim()
            val f = obj.optString("fixes", "").trim()
            val m = obj.optString("macros", "").trim()
            if (g.isNotBlank()) setGroqKey(ctx, g)
            if (d.isNotBlank()) setDeepgramKey(ctx, d)
            if (e.isNotBlank()) setElevenLabsKey(ctx, e)
            if (f.isNotBlank()) {
                val merged = (getPersonalDict(ctx).lines() + f.lines())
                    .map { it.trim() }
                    .filter { it.isNotEmpty() && "=" in it }
                    .distinctBy { it.substringBefore('=').trim().lowercase() }
                    .joinToString("\n")
                setPersonalDict(ctx, merged)
            }
            if (m.isNotBlank()) {
                val mergedM = (getVoiceMacros(ctx).lines() + m.lines())
                    .map { it.trim() }
                    .filter { it.isNotEmpty() && "=" in it }
                    .distinctBy { it.substringBefore('=').trim().lowercase() }
                    .joinToString("\n")
                setVoiceMacros(ctx, mergedM)
            }
            g.isNotBlank() || d.isNotBlank() || e.isNotBlank() || f.isNotBlank() || m.isNotBlank()
        } catch (_: Exception) {
            false
        }
    }

    fun isAutoListen(ctx: Context): Boolean =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(KEY_AUTO_LISTEN, false)

    fun setAutoListen(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_AUTO_LISTEN, enabled)
            .apply()
    }

    fun isUseBtMic(ctx: Context): Boolean =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(KEY_USE_BT_MIC, false)

    fun setUseBtMic(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_USE_BT_MIC, enabled)
            .apply()
    }

    fun getPersonalDict(ctx: Context): String =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(KEY_PERSONAL_DICT, "") ?: ""

    fun setPersonalDict(ctx: Context, raw: String) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putString(KEY_PERSONAL_DICT, raw.trim())
            .apply()
    }

    fun appendPersonalFix(ctx: Context, wrong: String, right: String) {
        val w = wrong.trim()
        val r = right.trim()
        if (w.isEmpty() || r.isEmpty() || w.equals(r, ignoreCase = true)) return
        val existing = getPersonalDict(ctx).lines().filter { it.isNotBlank() }.toMutableList()
        val prefix = "${w.lowercase()}="
        existing.removeAll { it.substringBefore('=').trim().lowercase() + "=" == prefix }
        existing.add("$w = $r")
        setPersonalDict(ctx, existing.joinToString("\n"))
    }

    fun appendHistory(ctx: Context, text: String) {
        val clean = text.trim()
        if (clean.length < 4) return
        val list = getHistory(ctx).toMutableList()
        list.removeAll { it == clean }
        list.add(0, clean)
        val arr = JSONArray()
        list.take(15).forEach { arr.put(it) }
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putString(KEY_DICTATION_HISTORY, arr.toString())
            .apply()
    }

    fun getHistory(ctx: Context): List<String> {
        val raw = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .getString(KEY_DICTATION_HISTORY, "[]") ?: "[]"
        return try {
            val arr = JSONArray(raw)
            val out = ArrayList<String>(arr.length())
            for (i in 0 until arr.length()) {
                val s = arr.optString(i, "").trim()
                if (s.isNotEmpty()) out.add(s)
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }
}
