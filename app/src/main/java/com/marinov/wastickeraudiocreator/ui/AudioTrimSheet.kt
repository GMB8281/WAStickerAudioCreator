package com.marinov.wastickeraudiocreator.ui

import android.media.MediaPlayer
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.LayoutInflater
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
 * Timeline over the FULL audio duration with a max 10 s window.
 * Reopening restores the CURRENT selection (always absolute into the original).
 *
 * PRECISION: preview uses SEEK_CLOSEST so what you hear starts exactly where
 * the native Opus trim will cut (the trim itself is sample-accurate).
 */
class AudioTrimSheet : BottomSheetDialogFragment() {

    interface Listener {
        fun onAudioTrimSelected(startMs: Long, endMs: Long)
    }

    private var durationMs = 0L
    private var initialStartMs = 0L
    private var initialEndMs = 0L
    private var opusPath: String? = null

    private var player: MediaPlayer? = null
    private var prepared = false
    private var seeking = false
    private var seekStartedAt = 0L
    private var playing = false

    private var windowStartMs = 0L
    private var windowEndMs = 0L

    private val handler = Handler(Looper.getMainLooper())
    private var btnPlay: MaterialButton? = null
    private var adjusting = false
    private var lastA = 0f

    private val seekRunnable = Runnable {
        val mp = player ?: return@Runnable
        if (!prepared || seeking) return@Runnable
        val pos = runCatching { mp.currentPosition.toLong() }.getOrDefault(windowStartMs)
        if (pos < windowStartMs || pos >= windowEndMs) seekToStart()
    }

    private val tick = object : Runnable {
        override fun run() {
            val mp = player
            if (mp != null && prepared) {
                if (seeking && SystemClock.elapsedRealtime() - seekStartedAt > 1500) {
                    seeking = false
                }
                val pos = runCatching { mp.currentPosition.toLong() }.getOrDefault(0L)
                if (playing && !seeking && pos >= windowEndMs) seekToStart()
            }
            handler.postDelayed(this, 30)
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = inflater.inflate(R.layout.sheet_audio_trim, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        durationMs = arguments?.getLong(ARG_DURATION_MS, 0L) ?: 0L
        initialStartMs = arguments?.getLong(ARG_START_MS, 0L) ?: 0L
        initialEndMs = arguments?.getLong(ARG_END_MS, 0L) ?: 0L
        opusPath = arguments?.getString(ARG_OPUS_PATH)

        btnPlay = view.findViewById(R.id.btn_play)
        view.findViewById<TextView>(R.id.tv_original_duration).text =
            getString(R.string.original_duration, formatSeconds(durationMs / 1000f))

        val slider = view.findViewById<RangeSlider>(R.id.slider_trim)
        val tvInterval = view.findViewById<TextView>(R.id.tv_selected_interval)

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
        updateIntervalLabel(slider, tvInterval)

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
            updateIntervalLabel(s, tvInterval)
            handler.removeCallbacks(seekRunnable)
            handler.postDelayed(seekRunnable, 120)
        }

        btnPlay?.setOnClickListener {
            if (playing) {
                playing = false
                runCatching { player?.pause() }
            } else {
                playing = true
                ensurePlayer()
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

        view.findViewById<MaterialButton>(R.id.btn_apply).setOnClickListener {
            val values = slider.values
            if (values.size >= 2) {
                val startMs = Math.round(values[0] * 1000f).toLong()
                val endMs = Math.round(values[1] * 1000f).toLong()
                (requireActivity() as? Listener)?.onAudioTrimSelected(startMs, endMs)
            }
            dismissAllowingStateLoss()
        }

        handler.postDelayed(tick, 30)
    }

    // ------------------------------------------------------------------
    // Playback (created once, then only seeked)
    // ------------------------------------------------------------------

    private fun ensurePlayer() {
        if (player != null) return
        val path = opusPath ?: return
        try {
            player = MediaPlayer().apply {
                setDataSource(path)
                setOnPreparedListener {
                    prepared = true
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
            // ignore
        }
    }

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
        btnPlay = null
    }

    // ------------------------------------------------------------------

    private fun updateIntervalLabel(slider: RangeSlider, tv: TextView) {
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
        const val TAG = "audio_trim_sheet"
        private const val ARG_DURATION_MS = "duration_ms"
        private const val ARG_OPUS_PATH = "opus_path"
        private const val ARG_START_MS = "start_ms"
        private const val ARG_END_MS = "end_ms"
        private const val MAX_WINDOW_SECONDS = 10f

        fun newInstance(
            durationMs: Long,
            opusPath: String,
            startMs: Long = 0L,
            endMs: Long = 0L
        ): AudioTrimSheet {
            return AudioTrimSheet().apply {
                arguments = Bundle().apply {
                    putLong(ARG_DURATION_MS, durationMs)
                    putString(ARG_OPUS_PATH, opusPath)
                    putLong(ARG_START_MS, startMs)
                    putLong(ARG_END_MS, endMs)
                }
            }
        }
    }
}