package com.marinov.wastickeraudiocreator.ui

import android.media.MediaPlayer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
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
 * Reopening restores the CURRENT selection, so the user can freely change
 * their mind — the window is always absolute into the original file.
 */
class AudioTrimSheet : BottomSheetDialogFragment() {

    interface Listener {
        fun onAudioTrimSelected(startMs: Long, endMs: Long)
    }

    private var durationMs = 0L
    private var initialStartMs = 0L
    private var initialEndMs = 0L
    private var opusPath: String? = null

    private var mediaPlayer: MediaPlayer? = null
    private val handler = Handler(Looper.getMainLooper())
    private var isPlaying = false
    private var adjusting = false
    private var lastA = 0f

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

        view.findViewById<TextView>(R.id.tv_original_duration).text =
            getString(R.string.original_duration, formatSeconds(durationMs / 1000f))

        val slider = view.findViewById<RangeSlider>(R.id.slider_trim)
        val tvInterval = view.findViewById<TextView>(R.id.tv_selected_interval)
        val btnPlay = view.findViewById<MaterialButton>(R.id.btn_play)

        val from = 0.0f
        val step = 0.1f
        val rawMax = max(from, durationMs / 1000f)
        val snappedMax = floorToStep(rawMax, from, step).coerceAtLeast(from + step)
        slider.valueFrom = from
        slider.stepSize = step
        slider.valueTo = snappedMax

        // Restore the current window (or default to the first 10 s).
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
            updateIntervalLabel(s, tvInterval)
            if (isPlaying) {
                restartPlayback(va, vb)
            }
        }

        btnPlay.setOnClickListener {
            if (isPlaying) {
                pausePlayback()
            } else {
                val values = slider.values
                if (values.size >= 2) startPlayback(values[0], values[1])
            }
            updatePlayButton(btnPlay)
        }

        view.findViewById<MaterialButton>(R.id.btn_apply).setOnClickListener {
            val values = slider.values
            if (values.size >= 2) {
                val startMs = (values[0] * 1000).toLong()
                val endMs = (values[1] * 1000).toLong()
                (requireActivity() as? Listener)?.onAudioTrimSelected(startMs, endMs)
            }
            dismissAllowingStateLoss()
        }
    }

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

    private fun updatePlayButton(btn: MaterialButton) {
        if (isPlaying) {
            btn.setIconResource(R.drawable.ic_pause)
            btn.contentDescription = "Pause"
        } else {
            btn.setIconResource(R.drawable.ic_play)
            btn.contentDescription = "Preview"
        }
    }

    private fun startPlayback(startSec: Float, endSec: Float) {
        val path = opusPath ?: return
        releasePlayer()
        try {
            mediaPlayer = MediaPlayer().apply {
                setDataSource(path)
                prepare()
                seekTo((startSec * 1000).toInt())
                start()
            }
            isPlaying = true
            scheduleCheckEnd(endSec)
        } catch (_: Exception) {
            // ignore
        }
    }

    private fun pausePlayback() {
        mediaPlayer?.pause()
        isPlaying = false
        handler.removeCallbacksAndMessages(null)
    }

    private fun restartPlayback(startSec: Float, endSec: Float) {
        pausePlayback()
        startPlayback(startSec, endSec)
        updatePlayButton(view?.findViewById(R.id.btn_play) ?: return)
    }

    private fun scheduleCheckEnd(endSec: Float) {
        handler.postDelayed({
            val mp = mediaPlayer ?: return@postDelayed
            if (mp.isPlaying && mp.currentPosition >= (endSec * 1000).toInt()) {
                // Loop inside the selected window instead of stopping.
                mp.seekTo(((endSec - MAX_WINDOW_SECONDS).coerceAtLeast(0f) * 0).toInt())
                val values = view?.findViewById<RangeSlider>(R.id.slider_trim)?.values
                if (values != null && values.size >= 2) {
                    mp.seekTo((values[0] * 1000).toInt())
                }
                scheduleCheckEnd(endSec)
            } else if (isPlaying) {
                scheduleCheckEnd(endSec)
            }
        }, 50)
    }

    private fun releasePlayer() {
        mediaPlayer?.release()
        mediaPlayer = null
        handler.removeCallbacksAndMessages(null)
    }

    override fun onDestroyView() {
        super.onDestroyView()
        releasePlayer()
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