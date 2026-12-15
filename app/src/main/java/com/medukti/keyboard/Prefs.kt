package com.medukti.keyboard

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

enum class AsrEngineType(val label: String, val badge: String) {
    ODIA("ଓ — Odia (Scribe v3 + Deepgram Backup)", "ଓ"),
    MEDICAL("🩺 — Medical / English (Groq + Deepgram Backup)", "🩺"),
    HINGLISH("हin — Hinglish + Medical (Groq + Deepgram Backup)", "हin"),
}

object Prefs {
    private const val FILE = "medukti_prefs"
    private const val KEY_ENGINE = "asr_engine"
    private const val KEY_GROQ_KEY = "groq_api_key"
    private const val KEY_DEEPGRAM_KEY = "deepgram_api_key"
    private const val KEY_ELEVENLABS_KEY = "elevenlabs_api_key"
    private const val KEY_AUTO_LISTEN = "auto_listen_ime"
    private const val KEY_USE_BT_MIC = "use_bt_headset_mic"
    private const val KEY_PERSONAL_DICT = "personal_dictionary"
    private const val KEY_DICTATION_HISTORY = "dictation_history_v1"

    fun getEngine(ctx: Context): AsrEngineType {
        val raw = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .getString(KEY_ENGINE, AsrEngineType.MEDICAL.name)
        return when (raw) {
            "ODIA", "GEMINI_ODIA" -> AsrEngineType.ODIA
            "HINGLISH", "GROQ_HINGLISH" -> AsrEngineType.HINGLISH
            else -> AsrEngineType.MEDICAL
        }
    }

    fun isOdiaEngine(e: AsrEngineType): Boolean = e == AsrEngineType.ODIA

    fun isIndicScriptEngine(e: AsrEngineType): Boolean = e == AsrEngineType.ODIA

    fun setEngine(ctx: Context, engine: AsrEngineType) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putString(KEY_ENGINE, engine.name)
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

    fun exportAllBundle(ctx: Context): String {
        val obj = JSONObject()
        obj.put("groq", getGroqKey(ctx))
        obj.put("deepgram", getDeepgramKey(ctx))
        obj.put("elevenlabs", getElevenLabsKey(ctx))
        obj.put("fixes", getPersonalDict(ctx))
        return obj.toString()
    }

    fun importAllBundle(ctx: Context, rawJson: String): Boolean {
        return try {
            val obj = JSONObject(rawJson.trim())
            val g = obj.optString("groq", "").trim()
            val d = obj.optString("deepgram", "").trim()
            val e = obj.optString("elevenlabs", "").trim()
            val f = obj.optString("fixes", "").trim()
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
            g.isNotBlank() || d.isNotBlank() || e.isNotBlank() || f.isNotBlank()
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
