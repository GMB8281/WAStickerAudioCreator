package com.marinov.wastickeraudiocreator.ui

import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.button.MaterialButton
import com.google.android.material.slider.RangeSlider
import com.marinov.wastickeraudiocreator.R
import java.util.Locale
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * WhatsApp-style trimmer:
 *  - opens PAUSED on the first frame of the window;
 *  - touching/moving the timeline always pauses and scrubs to the dragged edge;
 *  - playback only resumes when the user taps play, runs once through the
 *    window and stops back on the first frame (no seek loop = no flicker);
 *  - aspect ratio is done with TextureView.setTransform (never re-layouts).
 */
class VideoTrimSheet : BottomSheetDialogFragment() {

    interface Listener {
        fun onVideoTrimSelected(startMs: Long, endMs: Long)
    }

    private var durationMs = 0L
    private var initialStartMs = 0L
    private var initialEndMs = 0L
    private var videoPath: String? = null

    private var texture: TextureView? = null
    private var surface: Surface? = null
    private var player: MediaPlayer? = null
    private var prepared = false
    private var seeking = false
    private var pendingSeekMs: Long? = null
    private var playing = false
    private var videoW = 0
    private var videoH = 0

    private var windowStartMs = 0L
    private var windowEndMs = 0L
    private var scrubTargetMs = 0L

    private val handler = Handler(Looper.getMainLooper())
    private var btnPlay: MaterialButton? = null
    private var adjusting = false
    private var lastA = 0f

    private val scrubSeek = Runnable { requestSeek(scrubTargetMs) }

    private val seekWatchdog = Runnable {
        seeking = false
        if (pendingSeekMs != null) flushSeek()
        else if (playing) startClock()
    }

    /** Only alive while actually playing; stops the preview at the window end. */
    private val endTick = object : Runnable {
        override fun run() {
            val mp = player ?: return
            if (!playing || !prepared) return
            if (!seeking) {
                val pos = runCatching { mp.currentPosition.toLong() }.getOrDefault(windowEndMs)
                if (pos >= windowEndMs) {
                    stopAtStart()
                    return
                }
            }
            handler.postDelayed(this, 40)
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = inflater.inflate(R.layout.sheet_video_trim, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        durationMs = arguments?.getLong(ARG_DURATION_MS, 0L) ?: 0L
        initialStartMs = arguments?.getLong(ARG_START_MS, 0L) ?: 0L
        initialEndMs = arguments?.getLong(ARG_END_MS, 0L) ?: 0L
        videoPath = arguments?.getString(ARG_VIDEO_PATH)

        btnPlay = view.findViewById(R.id.btn_play)
        view.findViewById<TextView>(R.id.tv_video_duration).text =
            getString(R.string.original_duration, formatSeconds(durationMs / 1000f))

        val slider = view.findViewById<RangeSlider>(R.id.slider_video_trim)
        val tvWindow = view.findViewById<TextView>(R.id.tv_video_window)

        val from = 0.0f
        val step = 0.1f
        val rawMax = max(from, durationMs / 1000f)
        val snappedMax = floorToStep(rawMax, from, step).coerceAtLeast(from + step)
        slider.valueFrom = from
        slider.stepSize = step
        slider.valueTo = snappedMax

        val wantedEnd = if (initialEndMs > 0) initialEndMs / 1000f
        else min(rawMax, MAX_WINDOW_SECONDS)
        var a = floorToStep(initialStartMs / 1000f, from, step).coerceIn(from, snappedMax)
        var b = floorToStep(wantedEnd, from, step).coerceIn(from, snappedMax)
        if (b - a < step) {
            b = min(a + MAX_WINDOW_SECONDS, snappedMax)
            a = max(from, b - min(MAX_WINDOW_SECONDS, b - from))
            a = floorToStep(a, from, step)
            if (b - a < step) b = min(a + step, snappedMax)
        }
        if (b - a > MAX_WINDOW_SECONDS) {
            a = floorToStep(b - MAX_WINDOW_SECONDS, from, step).coerceAtLeast(from)
        }
        slider.setValues(a, b)
        lastA = a
        windowStartMs = Math.round(a * 1000f).toLong()
        windowEndMs = Math.round(b * 1000f).toLong()
        scrubTargetMs = windowStartMs
        updateWindowLabel(slider, tvWindow)

        slider.addOnChangeListener { s, _, fromUser ->
            if (adjusting) return@addOnChangeListener
            var va = s.values[0]
            var vb = s.values[1]
            val startMoved = va != lastA
            if (fromUser && vb - va > MAX_WINDOW_SECONDS + 0.001f) {
                adjusting = true
                if (startMoved) {
                    vb = (va + MAX_WINDOW_SECONDS).coerceAtMost(s.valueTo)
                    va = (vb - MAX_WINDOW_SECONDS).coerceAtLeast(s.valueFrom)
                } else {
                    va = (vb - MAX_WINDOW_SECONDS).coerceAtLeast(s.valueFrom)
                }
                s.values = listOf(va, vb)
                adjusting = false
            }
            lastA = va
            windowStartMs = Math.round(va * 1000f).toLong()
            windowEndMs = Math.round(vb * 1000f).toLong()
            updateWindowLabel(s, tvWindow)

            if (fromUser) {
                // Scrubbing always pauses; only the play button resumes.
                pauseNow()
                scrubTargetMs = if (startMoved) windowStartMs
                else (windowEndMs - 40L).coerceAtLeast(windowStartMs)
                handler.removeCallbacks(scrubSeek)
                handler.postDelayed(scrubSeek, 90)
            }
        }

        texture = view.findViewById<TextureView>(R.id.texture_preview).also { tv ->
            tv.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                    surface = Surface(st)
                    initPlayer()
                }

                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
                    applyTransform()
                }

                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                    releasePlayer()
                    surface?.release()
                    surface = null
                    return true
                }

                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
            }
        }

        btnPlay?.setOnClickListener {
            if (playing) {
                pauseNow()
                return@setOnClickListener
            }
            playing = true
            updatePlayButton()
            val mp = player
            if (mp == null || !prepared) return@setOnClickListener   // starts on prepare
            val pos = runCatching { mp.currentPosition.toLong() }.getOrDefault(0L)
            if (pos < windowStartMs || pos >= windowEndMs - 20L) {
                requestSeek(windowStartMs)                          // starts on seek complete
            } else {
                startClock()
            }
        }
        updatePlayButton()

        view.findViewById<MaterialButton>(R.id.btn_apply_video).setOnClickListener {
            pauseNow()
            val values = slider.values
            if (values.size >= 2) {
                val startMs = Math.round(values[0] * 1000f).toLong()
                val endMs = Math.round(values[1] * 1000f).toLong()
                (requireActivity() as? Listener)?.onVideoTrimSelected(startMs, endMs)
            }
            dismissAllowingStateLoss()
        }
    }

    // ------------------------------------------------------------------
    // Player
    // ------------------------------------------------------------------

    private fun initPlayer() {
        val path = videoPath ?: return
        val s = surface ?: return
        if (player != null) return
        try {
            player = MediaPlayer().apply {
                setDataSource(path)
                setSurface(s)
                setOnPreparedListener { mp ->
                    prepared = true
                    videoW = mp.videoWidth
                    videoH = mp.videoHeight
                    applyTransform()
                    runCatching { mp.isLooping = false }
                    requestSeek(windowStartMs)      // poster frame, stays paused
                    updatePlayButton()
                }
                setOnSeekCompleteListener {
                    seeking = false
                    handler.removeCallbacks(seekWatchdog)
                    if (pendingSeekMs != null) flushSeek()
                    else if (playing) startClock()
                }
                setOnErrorListener { _, _, _ -> true }
                prepareAsync()
            }
        } catch (_: Exception) {
            // Preview is best-effort; trimming still works without it.
        }
    }

    /** Coalesced seeks: at most one in flight + one pending. */
    private fun requestSeek(ms: Long) {
        pendingSeekMs = ms.coerceAtLeast(0L)
        if (!seeking) flushSeek()
    }

    private fun flushSeek() {
        val mp = player ?: return
        if (!prepared) return
        val target = pendingSeekMs ?: return
        pendingSeekMs = null
        seeking = true
        handler.removeCallbacks(seekWatchdog)
        handler.postDelayed(seekWatchdog, 2000)
        runCatching {
            if (Build.VERSION.SDK_INT >= 26) mp.seekTo(target, MediaPlayer.SEEK_CLOSEST)
            else mp.seekTo(target.toInt())
        }
    }

    private fun startClock() {
        runCatching { player?.start() }
        handler.removeCallbacks(endTick)
        handler.postDelayed(endTick, 40)
    }

    private fun pauseNow() {
        handler.removeCallbacks(endTick)
        if (playing) {
            playing = false
            runCatching { player?.pause() }
            updatePlayButton()
        }
    }

    /** End of window: stop and park on the first frame (never auto-loops). */
    private fun stopAtStart() {
        pauseNow()
        requestSeek(windowStartMs)
    }

    /** Letterbox via transform — no layoutParams churn, no surface resize. */
    private fun applyTransform() {
        val tv = texture ?: return
        if (videoW <= 0 || videoH <= 0) return
        val w = tv.width
        val h = tv.height
        if (w <= 0 || h <= 0) {
            tv.post { applyTransform() }
            return
        }
        val s = min(w.toFloat() / videoW, h.toFloat() / videoH)
        val m = Matrix()
        m.setScale((videoW * s) / w, (videoH * s) / h, w / 2f, h / 2f)
        tv.setTransform(m)
    }

    private fun updatePlayButton() {
        val btn = btnPlay ?: return
        if (playing) {
            btn.setIconResource(R.drawable.ic_pause)
            btn.contentDescription = "Pause"
        } else {
            btn.setIconResource(R.drawable.ic_play)
            btn.contentDescription = "Preview"
        }
    }

    private fun releasePlayer() {
        handler.removeCallbacks(endTick)
        handler.removeCallbacks(seekWatchdog)
        handler.removeCallbacks(scrubSeek)
        player?.let {
            runCatching { it.stop() }
            runCatching { it.release() }
        }
        player = null
        prepared = false
        seeking = false
        pendingSeekMs = null
        playing = false
    }

    override fun onPause() {
        super.onPause()
        pauseNow()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        releasePlayer()
        handler.removeCallbacksAndMessages(null)
        surface?.release()
        surface = null
        texture = null
        btnPlay = null
    }

    // ------------------------------------------------------------------

    private fun updateWindowLabel(slider: RangeSlider, tv: TextView) {
        val values = slider.values
        if (values.size >= 2) {
            tv.text = getString(
                R.string.selected_window,
                formatSeconds(values[0]),
                formatSeconds(values[1])
            )
        }
    }

    private fun formatSeconds(sec: Float): String =
        String.format(Locale.getDefault(), "%.1fs", sec)

    private fun floorToStep(value: Float, from: Float, step: Float): Float {
        if (step <= 0f) return value
        val n = floor(((value - from) / step).toDouble()).toFloat()
        return from + n * step
    }

    companion object {
        const val TAG = "video_trim_sheet"
        private const val ARG_DURATION_MS = "duration_ms"
        private const val ARG_START_MS = "start_ms"
        private const val ARG_END_MS = "end_ms"
        private const val ARG_VIDEO_PATH = "video_path"
        private const val MAX_WINDOW_SECONDS = 10f

        fun newInstance(
            durationMs: Long,
            startMs: Long,
            endMs: Long,
            videoPath: String
        ): VideoTrimSheet {
            return VideoTrimSheet().apply {
                arguments = Bundle().apply {
                    putLong(ARG_DURATION_MS, durationMs)
                    putLong(ARG_START_MS, startMs)
                    putLong(ARG_END_MS, endMs)
                    putString(ARG_VIDEO_PATH, videoPath)
                }
            }
        }
    }
}