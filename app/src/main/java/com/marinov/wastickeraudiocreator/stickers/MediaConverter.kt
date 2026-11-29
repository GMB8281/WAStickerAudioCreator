package com.marinov.wastickeraudiocreator.stickers

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Converts any common media format into the WhatsApp sticker formats.
 *
 * Decoding uses the Android platform (MediaMetadataRetriever / MediaCodec /
 * ImageDecoder) so every format the device supports is covered. ALL encoding
 * (WebP still/animated, Ogg Opus) happens in native Rust (MediaEncoder).
 */
object MediaConverter {

    const val FPS = 10
    const val MAX_WINDOW_MS = 10_000L
    private const val FRAME_MS = 1000L / FPS

    enum class Kind { WEBP, OPUS, VIDEO, AUDIO, IMAGE, UNKNOWN }

    data class Probe(
        val kind: Kind,
        val file: File,
        val durationMs: Long,
        val hasAudio: Boolean
    )

    data class VideoResult(
        val webp: File,
        val opus: File?,
        val startMs: Long,
        val endMs: Long
    )

    // ------------------------------------------------------------------
    // Probe
    // ------------------------------------------------------------------

    suspend fun probe(ctx: Context, uri: Uri): Probe = withContext(Dispatchers.IO) {
        val file = MediaUtils.copyUriToCache(ctx, uri, "bin")
        val head = ByteArray(8192)
        val n = runCatching { file.inputStream().use { it.read(head) } }.getOrDefault(-1)
        val hn = max(0, n)
        if (n >= 12 &&
            String(head, 0, 4, Charsets.US_ASCII) == "RIFF" &&
            String(head, 8, 4, Charsets.US_ASCII) == "WEBP"
        ) {
            return@withContext Probe(Kind.WEBP, file, 0, false)
        }
        if (n >= 4 && String(head, 0, 4, Charsets.US_ASCII) == "OggS" &&
            String(head, 0, hn, Charsets.ISO_8859_1).contains("OpusHead")
        ) {
            return@withContext Probe(Kind.OPUS, file, 0, true)
        }
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(file.absolutePath)
            val hasVideo = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == "yes"
            val hasAudio = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes"
            val dur = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            if (hasVideo) return@withContext Probe(Kind.VIDEO, file, dur, hasAudio)
            if (hasAudio) return@withContext Probe(Kind.AUDIO, file, dur, true)
        } catch (_: Exception) {
        } finally {
            runCatching { r.release() }
        }
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, opts)
        if (opts.outWidth > 0 && opts.outHeight > 0) {
            return@withContext Probe(Kind.IMAGE, file, 0, false)
        }
        Probe(Kind.UNKNOWN, file, 0, false)
    }

    // ------------------------------------------------------------------
    // Image -> 512x512 WebP (Rust)
    // ------------------------------------------------------------------

    suspend fun convertImage(ctx: Context, src: File, onProgress: (Int) -> Unit): File =
        withContext(Dispatchers.IO) {
            onProgress(5)
            val out = File(ctx.cacheDir, "img_${UUID.randomUUID()}.webp")
            val req = JSONObject()
                .put("src", src.absolutePath)
                .put("out_webp", out.absolutePath)
                .put("size", 512)
                .put("max_bytes", MediaUtils.MAX_IMAGE_BYTES)
            onProgress(20)
            var res = JSONObject(MediaEncoder.nativeEncodeImage(req.toString()))
            if (!res.optBoolean("ok")) {
                // Platform fallback for formats the Rust decoder doesn't know
                // (HEIC/HEIF and other exotic ones).
                val bmp = decodePlatform(src)
                    ?: throw IllegalStateException(
                        res.optString("error").ifEmpty { "cannot decode image" }
                    )
                val w = bmp.width
                val h = bmp.height
                val rgba = File(ctx.cacheDir, "rgba_${UUID.randomUUID()}.rgba")
                try {
                    val buf = ByteBuffer.allocate(w * h * 4)
                    bmp.copyPixelsToBuffer(buf)
                    bmp.recycle()
                    rgba.writeBytes(buf.array())
                    val req2 = JSONObject()
                        .put("rgba", rgba.absolutePath)
                        .put("width", w)
                        .put("height", h)
                        .put("out_webp", out.absolutePath)
                        .put("size", 512)
                        .put("max_bytes", MediaUtils.MAX_IMAGE_BYTES)
                    res = JSONObject(MediaEncoder.nativeEncodeImage(req2.toString()))
                    if (!res.optBoolean("ok")) {
                        throw IllegalStateException(
                            res.optString("error").ifEmpty { "image encode failed" }
                        )
                    }
                } finally {
                    rgba.delete()
                }
            }
            onProgress(100)
            out
        }

    private fun decodePlatform(file: File): Bitmap? = try {
        val b = if (Build.VERSION.SDK_INT >= 28) {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { d, _, _ ->
                d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
        } else {
            BitmapFactory.decodeFile(file.absolutePath)
        }
        if (b != null && b.config != Bitmap.Config.ARGB_8888) {
            b.copy(Bitmap.Config.ARGB_8888, false) ?: b
        } else b
    } catch (_: Exception) {
        null
    }

    // ------------------------------------------------------------------
    // Video -> animated WebP (+ Opus from the SAME window)
    // ------------------------------------------------------------------

    suspend fun convertVideo(
        ctx: Context,
        video: File,
        startMs: Long,
        endMs: Long,
        includeAudio: Boolean,
        onProgress: (Int) -> Unit
    ): VideoResult = withContext(Dispatchers.IO) {
        val start = max(0, startMs)
        val window = min(MAX_WINDOW_MS, max(FRAME_MS, endMs - start))
        val count = ceil(window.toDouble() / FRAME_MS).toInt()
            .coerceIn(1, (MAX_WINDOW_MS / FRAME_MS).toInt())

        val r = MediaMetadataRetriever()
        val framesFile = File(ctx.cacheDir, "frames_${UUID.randomUUID()}.rgba")
        var fw = 0
        var fh = 0
        try {
            r.setDataSource(video.absolutePath)
            val first = r.getFrameAtTime(start * 1000, MediaMetadataRetriever.OPTION_CLOSEST)
                ?: throw IllegalStateException("cannot decode video")
            val dims = fitInside(first.width, first.height, 512)
            fw = dims.first
            fh = dims.second
            var prev: ByteArray? = null
            FileOutputStream(framesFile).buffered(1 shl 20).use { fos ->
                for (i in 0 until count) {
                    val tUs = (start + i * FRAME_MS) * 1000
                    val raw = if (i == 0) first
                    else r.getFrameAtTime(tUs, MediaMetadataRetriever.OPTION_CLOSEST)
                    if (raw != null) {
                        val frame = toRgba(raw, fw, fh)
                        val buf = ByteBuffer.allocate(fw * fh * 4)
                        frame.copyPixelsToBuffer(buf)
                        val bytes = buf.array()
                        fos.write(bytes)
                        prev = bytes
                        if (frame !== raw) raw.recycle()
                        frame.recycle()
                    } else {
                        // Past the last frame: hold the previous one.
                        val p = prev ?: throw IllegalStateException("cannot decode video frame")
                        fos.write(p)
                    }
                    onProgress(((i + 1) * 70) / count)
                }
            }
        } finally {
            runCatching { r.release() }
        }
        if (fw <= 0 || fh <= 0) {
            framesFile.delete()
            throw IllegalStateException("cannot read video dimensions")
        }

        onProgress(72)
        val outWebp = File(ctx.cacheDir, "vid_${UUID.randomUUID()}.webp")
        try {
            val req = JSONObject()
                .put("frames_path", framesFile.absolutePath)
                .put("frame_width", fw)
                .put("frame_height", fh)
                .put("frame_count", count)
                .put("fps", FPS)
                .put("size", 512)
                .put("max_bytes", MediaUtils.MAX_IMAGE_BYTES)
                .put("max_duration_ms", MAX_WINDOW_MS.toInt())
                .put("out_webp", outWebp.absolutePath)
            val res = JSONObject(MediaEncoder.nativeEncodeAnim(req.toString()))
            if (!res.optBoolean("ok")) {
                throw IllegalStateException(res.optString("error").ifEmpty { "video encode failed" })
            }
        } finally {
            framesFile.delete()
        }
        onProgress(80)

        var opus: File? = null
        if (includeAudio) {
            val pcm = extractAudioPcm(video, start, start + window) { p ->
                onProgress(80 + p * 12 / 100)
            }
            if (pcm != null) {
                opus = runCatching { encodeOpus(ctx, pcm.data, pcm.sampleRate) }.getOrNull()
            }
        }
        onProgress(100)
        VideoResult(outWebp, opus, start, start + window)
    }

    private fun fitInside(w: Int, h: Int, box: Int): Pair<Int, Int> {
        val s = min(box.toFloat() / w, box.toFloat() / h)
        return max(1, (w * s).roundToInt()).coerceAtMost(box) to
                max(1, (h * s).roundToInt()).coerceAtMost(box)
    }

    private fun toRgba(src: Bitmap, w: Int, h: Int): Bitmap {
        var cur = src
        var owned = false
        if (cur.config != Bitmap.Config.ARGB_8888) {
            val c = cur.copy(Bitmap.Config.ARGB_8888, false)
            if (c != null) {
                if (owned) cur.recycle()
                cur = c
                owned = true
            }
        }
        if (cur.width != w || cur.height != h) {
            val s = Bitmap.createScaledBitmap(cur, w, h, true)
            if (s !== cur) {
                if (owned) cur.recycle()
                cur = s
            }
        }
        return cur
    }

    // ------------------------------------------------------------------
    // Any audio -> Ogg Opus (Rust)
    // ------------------------------------------------------------------

    suspend fun convertAudio(ctx: Context, src: File, onProgress: (Int) -> Unit): File =
        withContext(Dispatchers.IO) {
            // Fast path: already Ogg Opus within the size limit.
            val head = ByteArray(8192)
            val n = runCatching { src.inputStream().use { it.read(head) } }.getOrDefault(-1)
            if (n >= 4 && String(head, 0, 4, Charsets.US_ASCII) == "OggS" &&
                String(head, 0, max(0, n), Charsets.ISO_8859_1).contains("OpusHead") &&
                src.length() <= MediaUtils.MAX_AUDIO_BYTES
            ) {
                onProgress(100)
                return@withContext src
            }
            onProgress(10)
            val pcm = extractAudioPcm(src, 0, MAX_WINDOW_MS) { p ->
                onProgress(10 + p * 70 / 100)
            } ?: throw IllegalStateException("cannot decode audio")
            onProgress(85)
            val out = encodeOpus(ctx, pcm.data, pcm.sampleRate)
            onProgress(100)
            out
        }

    private fun encodeOpus(ctx: Context, pcm: ByteArray, sampleRate: Int): File {
        val pcmFile = File(ctx.cacheDir, "pcm_${UUID.randomUUID()}.pcm")
        pcmFile.writeBytes(pcm)
        try {
            val out = File(ctx.cacheDir, "aud_${UUID.randomUUID()}.opus")
            val req = JSONObject()
                .put("pcm_path", pcmFile.absolutePath)
                .put("sample_rate", sampleRate)
                .put("out_opus", out.absolutePath)
                .put("max_duration_ms", MAX_WINDOW_MS.toInt())
                .put("max_bytes", MediaUtils.MAX_AUDIO_BYTES)
                .put("bitrate", 64000)
            val res = JSONObject(MediaEncoder.nativeEncodeOpus(req.toString()))
            if (!res.optBoolean("ok")) {
                throw IllegalStateException(res.optString("error").ifEmpty { "audio encode failed" })
            }
            return out
        } finally {
            pcmFile.delete()
        }
    }

    // ------------------------------------------------------------------
    // MediaCodec PCM extraction (mono s16le, exact [startMs, endMs] window)
    // ------------------------------------------------------------------

    private class Pcm(val data: ByteArray, val sampleRate: Int)

    private fun extractAudioPcm(
        file: File,
        startMs: Long,
        endMs: Long,
        onProgress: (Int) -> Unit
    ): Pcm? {
        if (endMs <= startMs) return null
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(file.absolutePath)
            var track = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    track = i
                    format = f
                    break
                }
            }
            if (track < 0 || format == null) return null
            extractor.selectTrack(track)
            val mime = format.getString(MediaFormat.KEY_MIME)!!
            extractor.seekTo(startMs * 1000, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()

            var sampleRate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE))
                format.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 48000
            var channels = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT))
                format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2
            var floating = format.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                    format.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT

            val startUs = startMs * 1000
            val endUs = endMs * 1000
            val out = ByteArrayOutputStream()
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            val deadline = SystemClock.elapsedRealtime() + 60_000
            val maxBytes = 20 * 48000 * 2 // hard guard (~20 s of mono s16)

            while (!outputDone &&
                SystemClock.elapsedRealtime() < deadline &&
                out.size() < maxBytes
            ) {
                if (!inputDone) {
                    val ii = codec.dequeueInputBuffer(10_000)
                    if (ii >= 0) {
                        val buf = codec.getInputBuffer(ii)!!
                        val size = extractor.readSampleData(buf, 0)
                        if (size < 0) {
                            codec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            val pts = extractor.sampleTime
                            if (pts > endUs + 1_000_000) {
                                codec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                codec.queueInputBuffer(ii, 0, size, pts, 0)
                                extractor.advance()
                            }
                        }
                    }
                }
                val oi = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val f = codec.outputFormat
                        if (f.containsKey(MediaFormat.KEY_SAMPLE_RATE))
                            sampleRate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        if (f.containsKey(MediaFormat.KEY_CHANNEL_COUNT))
                            channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        floating = f.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                                f.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                    }
                    oi >= 0 -> {
                        if (info.size > 0 && sampleRate > 0 && channels > 0) {
                            val bps = if (floating) 4 else 2
                            val totalSamples = info.size / (channels * bps)
                            if (totalSamples > 0) {
                                val bufStartUs = info.presentationTimeUs
                                val from = (((startUs - bufStartUs) * sampleRate) / 1_000_000L)
                                    .coerceAtLeast(0)
                                val to = (((endUs - bufStartUs) * sampleRate + 999_999L) / 1_000_000L)
                                    .coerceAtMost(totalSamples.toLong())
                                if (to > from) {
                                    val buf = codec.getOutputBuffer(oi)!!
                                    buf.order(ByteOrder.LITTLE_ENDIAN)
                                    val keep = (to - from).toInt()
                                    val mono = ByteArray(keep * 2)
                                    var mo = 0
                                    if (floating) {
                                        for (s in from.toInt() until to.toInt()) {
                                            var acc = 0f
                                            for (c in 0 until channels) {
                                                acc += buf.getFloat(info.offset + (s * channels + c) * 4)
                                            }
                                            val v = (acc / channels).coerceIn(-1f, 1f)
                                            val q = (v * 32767f).roundToInt().coerceIn(-32768, 32767)
                                            mono[mo++] = (q and 0xFF).toByte()
                                            mono[mo++] = ((q shr 8) and 0xFF).toByte()
                                        }
                                    } else {
                                        for (s in from.toInt() until to.toInt()) {
                                            var acc = 0
                                            for (c in 0 until channels) {
                                                acc += buf.getShort(info.offset + (s * channels + c) * 2).toInt()
                                            }
                                            val q = (acc / channels).coerceIn(-32768, 32767)
                                            mono[mo++] = (q and 0xFF).toByte()
                                            mono[mo++] = ((q shr 8) and 0xFF).toByte()
                                        }
                                    }
                                    out.write(mono)
                                }
                                val posMs = (bufStartUs + totalSamples * 1_000_000L / sampleRate) / 1000
                                val span = (endMs - startMs).coerceAtLeast(1)
                                onProgress((((posMs - startMs) * 100) / span).toInt().coerceIn(0, 100))
                            }
                        }
                        codec.releaseOutputBuffer(oi, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                            outputDone = true
                        }
                    }
                }
            }
            if (out.size() == 0) return null
            return Pcm(out.toByteArray(), sampleRate)
        } catch (_: Exception) {
            return null
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }
}