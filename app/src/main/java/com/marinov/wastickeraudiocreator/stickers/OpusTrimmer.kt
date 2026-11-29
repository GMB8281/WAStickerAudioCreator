package com.marinov.wastickeraudiocreator.stickers

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Ogg Opus interval trim in native Rust (page surgery, no re-encode).
 * The source is ALWAYS the original, untrimmed file, so trimming again
 * simply replaces the window instead of accumulating cuts.
 */
object OpusTrimmer {

    suspend fun trim(ctx: Context, src: File, startMs: Long, endMs: Long): File =
        withContext(Dispatchers.IO) {
            val out = File(ctx.cacheDir, "trim_${UUID.randomUUID()}.opus")
            val req = JSONObject()
                .put("src_opus", src.absolutePath)
                .put("out_opus", out.absolutePath)
                .put("start_ms", startMs.coerceAtLeast(0))
                .put("end_ms", endMs.coerceAtLeast(0))
                .put("max_duration_ms", MediaConverter.MAX_WINDOW_MS.toInt())
            val res = JSONObject(MediaEncoder.nativeTrimOpus(req.toString()))
            if (!res.optBoolean("ok")) {
                out.delete()
                throw IllegalStateException(
                    res.optString("error").ifEmpty { "audio trim failed" }
                )
            }
            out
        }
}