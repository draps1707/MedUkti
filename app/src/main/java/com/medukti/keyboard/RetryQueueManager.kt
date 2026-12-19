package com.medukti.keyboard

import android.content.Context
import java.io.File

data class PendingRetryClip(
    val id: String,
    val engine: AsrEngineType,
    val audio: EncodedAudio,
    val createdAtMs: Long
)

/**
 * Tiny disk ring-buffer (max 5 clips, auto-pruned after 30 min) so a hospital dead-zone
 * or Jio drop NEVER throws away a finished dictation.
 */
object RetryQueueManager {

    private const val DIR_NAME = "medukti_retry"
    private const val MAX_CLIPS = 5
    private const val MAX_AGE_MS = 30 * 60 * 1000L

    private fun retryDir(ctx: Context): File {
        val dir = File(ctx.cacheDir, DIR_NAME)
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun pruneOld(ctx: Context) {
        val now = System.currentTimeMillis()
        val files = retryDir(ctx).listFiles()?.sortedBy { it.lastModified() } ?: return
        for (f in files) {
            if (now - f.lastModified() > MAX_AGE_MS) {
                try { f.delete() } catch (_: Exception) {}
            }
        }
        val remaining = retryDir(ctx).listFiles()?.sortedBy { it.lastModified() } ?: return
        if (remaining.size > MAX_CLIPS) {
            for (i in 0 until remaining.size - MAX_CLIPS) {
                try { remaining[i].delete() } catch (_: Exception) {}
            }
        }
    }

    @Synchronized
    fun enqueue(ctx: Context, engine: AsrEngineType, audio: EncodedAudio): Int {
        if (audio.bytes.size < 128) return count(ctx)
        pruneOld(ctx)
        val ext = when {
            audio.filename.endsWith(".ogg", ignoreCase = true) -> "ogg"
            audio.filename.endsWith(".flac", ignoreCase = true) -> "flac"
            else -> "wav"
        }
        val ts = System.currentTimeMillis()
        val file = File(retryDir(ctx), "${ts}_${engine.name}.$ext")
        try {
            file.writeBytes(audio.bytes)
        } catch (_: Exception) {
        }
        pruneOld(ctx)
        return count(ctx)
    }

    @Synchronized
    fun count(ctx: Context): Int {
        pruneOld(ctx)
        return retryDir(ctx).listFiles()?.count { it.isFile && it.length() > 128 } ?: 0
    }

    @Synchronized
    fun peekNewest(ctx: Context): PendingRetryClip? {
        pruneOld(ctx)
        val files = retryDir(ctx).listFiles()
            ?.filter { it.isFile && it.length() > 128 }
            ?.sortedByDescending { it.lastModified() }
            ?: return null
        val f = files.firstOrNull() ?: return null
        val base = f.nameWithoutExtension
        val ext = f.extension.lowercase()
        val parts = base.split("_", limit = 2)
        val engine = when (parts.getOrNull(1)) {
            AsrEngineType.ODIA.name -> AsrEngineType.ODIA
            AsrEngineType.HINGLISH.name -> AsrEngineType.HINGLISH
            else -> AsrEngineType.MEDICAL
        }
        val (mime, label) = when (ext) {
            "ogg" -> "audio/ogg" to "Opus"
            "flac" -> "audio/flac" to "FLAC"
            else -> "audio/wav" to "WAV"
        }
        return try {
            val bytes = f.readBytes()
            PendingRetryClip(
                id = f.name,
                engine = engine,
                audio = EncodedAudio(bytes, "audio.$ext", mime, label),
                createdAtMs = f.lastModified()
            )
        } catch (_: Exception) {
            null
        }
    }

    @Synchronized
    fun remove(ctx: Context, id: String) {
        try { File(retryDir(ctx), id).delete() } catch (_: Exception) {}
    }

    @Synchronized
    fun clearAll(ctx: Context) {
        retryDir(ctx).listFiles()?.forEach {
            try { it.delete() } catch (_: Exception) {}
        }
    }
}
