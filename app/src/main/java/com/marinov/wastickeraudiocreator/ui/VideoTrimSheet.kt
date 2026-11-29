package com.marinov.wastickeraudiocreator.ui

import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.LayoutInflater
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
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
 * Timeline over the FULL video duration with real playback of the selected
 * window (max 10 s, looping).
 *
 * PRECISION: the preview must start at EXACTLY the same instant the encoder
 * will use. MediaPlayer.seekTo(int) implies SEEK_PREVIOUS_SYNC (previous
 * keyframe!), which made the preview start earlier than the real cut. We use
 * SEEK_CLOSEST on API 26+, and on API 24/25 the surface stays hidden until the
 * clock reaches the window start, so no pre-roll frame is ever shown.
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
    private var seekStartedAt = 0L
    private var playing = true          // autoplay inside the window
    private var videoW = 0
    private var videoH = 0

    private var windowStartMs = 0L
    private var windowEndMs = 0L

    private val handler = Handler(Looper.getMainLooper())
    private var btnPlay: MaterialButton? = null
    private var adjusting = false
    private var lastA = 0f

    /** Debounced seek while the user drags the timeline. */
    private val seekRunnable = Runnable {
        val mp = player ?: return@Runnable
        if (!prepared || seeking) return@Runnable
        val pos = runCatching { mp.currentPosition.toLong() }.getOrDefault(windowStartMs)
        if (pos < windowStartMs || pos >= windowEndMs) seekToStart()
    }

    /** Keeps playback looping inside [windowStartMs, windowEndMs]. */
    private val tick = object : Runnable {
        override fun run() {
            val mp = player
            if (mp != null && prepared) {
                // Watchdog: never stay stuck if a seek callback is lost.
                if (seeking && SystemClock.elapsedRealtime() - seekStartedAt > 1500) {
                    seeking = false
                }
                val pos = runCatching { mp.currentPosition.toLong() }.getOrDefault(0L)
                if (playing && !seeking && pos >= windowEndMs) {
                    seekToStart()
                }
                // Hide pre-roll frames (API < 26 seeks to the previous keyframe).
                val want = if (pos >= windowStartMs - 40) View.VISIBLE else View.INVISIBLE
                texture?.let { if (it.visibility != want) it.visibility = want }
            }
            handler.postDelayed(this, 30)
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
        updateWindowLabel(slider, tvWindow)

        slider.addOnChangeListener { s, _, fromUser ->
            if (adjusting) return@addOnChangeListener
            var va = s.values[0]
            var vb = s.values[1]
            if (fromUser && vb - va > MAX_WINDOW_SECONDS + 0.001f) {
                adjusting = true
                if (va != lastA) {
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
            handler.removeCallbacks(seekRunnable)
            handler.postDelayed(seekRunnable, 120)
        }

        texture = view.findViewById<TextureView>(R.id.texture_preview).also { tv ->
            tv.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                    surface = Surface(st)
                    initPlayer()
                }

                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}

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
                playing = false
                runCatching { player?.pause() }
            } else {
                playing = true
                val mp = player
                if (mp != null && prepared) {
                    val pos = runCatching { mp.currentPosition.toLong() }.getOrDefault(0L)
                    if (pos < windowStartMs || pos >= windowEndMs) seekToStart()
                    else runCatching { mp.start() }
                }
            }
            updatePlayButton()
        }
        updatePlayButton()

        view.findViewById<MaterialButton>(R.id.btn_apply_video).setOnClickListener {
            val values = slider.values
            if (values.size >= 2) {
                val startMs = Math.round(values[0] * 1000f).toLong()
                val endMs = Math.round(values[1] * 1000f).toLong()
                (requireActivity() as? Listener)?.onVideoTrimSelected(startMs, endMs)
            }
            dismissAllowingStateLoss()
        }

        handler.postDelayed(tick, 30)
    }

    // ------------------------------------------------------------------
    // Playback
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
                    applyAspect()
                    runCatching { mp.isLooping = false }
                    seekToStart()
                    updatePlayButton()
                }
                setOnSeekCompleteListener {
                    seeking = false
                    if (playing) runCatching { player?.start() }
                }
                setOnErrorListener { _, _, _ -> true }
                prepareAsync()
            }
        } catch (_: Exception) {
            // Preview is best-effort; trimming still works without it.
        }
    }

    /** Frame-accurate seek (SEEK_CLOSEST), with a safe fallback on API 24/25. */
    private fun seekPrecise(mp: MediaPlayer, ms: Long) {
        if (Build.VERSION.SDK_INT >= 26) {
            mp.seekTo(ms, MediaPlayer.SEEK_CLOSEST)
        } else {
            mp.seekTo(ms.toInt())
        }
    }

    private fun seekToStart() {
        val mp = player ?: return
        if (!prepared) return
        seeking = true
        seekStartedAt = SystemClock.elapsedRealtime()
        runCatching { seekPrecise(mp, windowStartMs) }
    }

    /** Fit the TextureView inside its container preserving the aspect ratio. */
    private fun applyAspect() {
        val tv = texture ?: return
        val parent = tv.parent as? FrameLayout ?: return
        if (videoW <= 0 || videoH <= 0) return
        val pw = parent.width
        val ph = parent.height
        if (pw <= 0 || ph <= 0) {
            tv.post { applyAspect() }
            return
        }
        val s = min(pw.toFloat() / videoW, ph.toFloat() / videoH)
        val lp = tv.layoutParams as FrameLayout.LayoutParams
        lp.width = max(1, (videoW * s).toInt())
        lp.height = max(1, (videoH * s).toInt())
        lp.gravity = Gravity.CENTER
        tv.layoutParams = lp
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
        player?.let {
            runCatching { it.stop() }
            runCatching { it.release() }
        }
        player = null
        prepared = false
        seeking = false
    }

    override fun onPause() {
        super.onPause()
        runCatching { player?.pause() }
    }

    override fun onResume() {
        super.onResume()
        if (playing && prepared && !seeking) runCatching { player?.start() }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        handler.removeCallbacksAndMessages(null)
        releasePlayer()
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