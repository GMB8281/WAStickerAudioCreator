package com.marinov.wastickeraudiocreator.stickers

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File

/**
 * Everything the conversion/render pipeline drops in cacheDir is disposable
 * once the sticker has been created (final media lives in filesDir/media).
 * The wa_stage directory is owned by the native root operations and is left
 * untouched here.
 */
object MediaCache {

    private val PREFIXES = arrayOf(
        "pick_",        // SAF copies of the picked files
        "img_",         // image -> webp
        "vid_",         // video -> animated webp
        "aud_",         // audio -> opus
        "frames_",      // raw RGBA video frames
        "pcm_",         // raw PCM
        "rgba_",        // raw RGBA fallback
        "trim_",        // trimmed opus
        "ov_",          // overlay RGBA
        "anim_",        // re-encoded animation
        "opus_",        // opus written by the animated exporter
        "final_opus_",  // legacy trimmed audio
        "tray_"         // pack tray png
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Fire-and-forget: survives the dismissal of the sheet that triggered it. */
    fun purgeLater(context: Context) {
        val app = context.applicationContext
        scope.launch { purge(app) }
    }

    fun purge(context: Context) {
        val dir = context.cacheDir ?: return
        val files = dir.listFiles() ?: return
        for (f in files) {
            if (!f.isFile) continue
            val name = f.name
            if (PREFIXES.any { name.startsWith(it) }) runCatching { f.delete() }
        }
    }

    fun sizeOf(context: Context): Long {
        val dir = context.cacheDir ?: return 0L
        var total = 0L
        dir.walkTopDown().forEach { if (it.isFile) total += it.length() }
        return total
    }

    private fun File.walkTopDown(): Sequence<File> = sequence {
        val stack = ArrayDeque<File>()
        stack.addLast(this@walkTopDown)
        while (stack.isNotEmpty()) {
            val f = stack.removeLast()
            yield(f)
            f.listFiles()?.forEach { stack.addLast(it) }
        }
    }
}