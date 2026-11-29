package com.marinov.wastickeraudiocreator.ui

import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.button.MaterialButton
import com.google.android.material.slider.RangeSlider
import com.marinov.wastickeraudiocreator.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Timeline over the FULL video duration. The selected window (max 10 s)
 * is applied to video frames AND audio together (unified cut).
 */
class VideoTrimSheet : BottomSheetDialogFragment() {

    interface Listener {
        fun onVideoTrimSelected(startMs: Long, endMs: Long)
    }

    private var durationMs = 0L
    private var initialStartMs = 0L
    private var initialEndMs = 0L
    private var videoPath: String? = null
    private var hasAudio = false

    private var mediaPlayer: MediaPlayer? = null
    private val handler = Handler(Looper.getMainLooper())
    private var isPlaying = false
    private var adjusting = false
    private var lastA = 0f
    private var previewJob: Job? = null
    private var ivPreview: ImageView? = null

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
        hasAudio = arguments?.getBoolean(ARG_HAS_AUDIO, false) ?: false

        ivPreview = view.findViewById(R.id.iv_video_preview)
        view.findViewById<TextView>(R.id.tv_video_duration).text =
            getString(R.string.original_duration, formatSeconds(durationMs / 1000f))

        val slider = view.findViewById<RangeSlider>(R.id.slider_video_trim)
        val tvWindow = view.findViewById<TextView>(R.id.tv_video_window)
        val btnPlay = view.findViewById<MaterialButton>(R.id.btn_play)

        val from = 0.0f
        val step = 0.1f
        val rawMax = max(from, durationMs / 1000f)
        val snappedMax = floorToStep(rawMax, from, step).coerceAtLeast(from + step)
        slider.valueFrom = from
        slider.stepSize = step
        slider.valueTo = snappedMax

        var a = floorToStep(initialStartMs / 1000f, from, step).coerceIn(from, snappedMax)
        var b = floorToStep(initialEndMs / 1000f, from, step).coerceIn(from, snappedMax)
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
        updateWindowLabel(slider, tvWindow)
        schedulePreview(a)

        slider.addOnChangeListener { s, _, fromUser ->
            if (adjusting) return@addOnChangeListener
            var va = s.values[0]
            var vb = s.values[1]
            if (fromUser && vb - va > MAX_WINDOW_SECONDS + 0.001f) {
                adjusting = true
                if (va != lastA) {
                    // Start thumb moved: push the end forward.
                    vb = (va + MAX_WINDOW_SECONDS).coerceAtMost(s.valueTo)
                    va = (vb - MAX_WINDOW_SECONDS).coerceAtLeast(s.valueFrom)
                } else {
                    // End thumb moved: pull the start forward.
                    va = (vb - MAX_WINDOW_SECONDS).coerceAtLeast(s.valueFrom)
                }
                s.values = listOf(va, vb)
                adjusting = false
            }
            lastA = va
            updateWindowLabel(s, tvWindow)
            schedulePreview(va)
            if (isPlaying) {
                restartPlayback(va, vb)
            }
        }

        if (!hasAudio) {
            btnPlay.visibility = View.GONE
        }
        btnPlay.setOnClickListener {
            if (isPlaying) {
                pausePlayback()
            } else {
                val values = slider.values
                if (values.size >= 2) {
                    startPlayback(values[0], values[1])
                }
            }
            updatePlayButton(btnPlay)
        }

        view.findViewById<MaterialButton>(R.id.btn_apply_video).setOnClickListener {
            val values = slider.values
            if (values.size >= 2) {
                val startMs = (values[0] * 1000).toLong()
                val endMs = (values[1] * 1000).toLong()
                (requireActivity() as? Listener)?.onVideoTrimSelected(startMs, endMs)
            }
            dismissAllowingStateLoss()
        }
    }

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

    // ------------------------------------------------------------------
    // Frame preview (debounced)
    // ------------------------------------------------------------------

    private fun schedulePreview(startSec: Float) {
        previewJob?.cancel()
        val path = videoPath ?: return
        previewJob = lifecycleScope.launch {
            delay(200)
            val bmp = withContext(Dispatchers.IO) {
                val r = MediaMetadataRetriever()
                try {
                    r.setDataSource(path)
                    r.getFrameAtTime(
                        (startSec * 1000).toLong() * 1000,
                        MediaMetadataRetriever.OPTION_CLOSEST
                    )
                } catch (_: Exception) {
                    null
                } finally {
                    runCatching { r.release() }
                }
            }
            if (bmp != null) ivPreview?.setImageBitmap(bmp)
        }
    }

    // ------------------------------------------------------------------
    // Audio preview of the window
    // ------------------------------------------------------------------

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
        val path = videoPath ?: return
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
                mp.pause()
                isPlaying = false
                updatePlayButton(view?.findViewById(R.id.btn_play) ?: return@postDelayed)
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
        previewJob?.cancel()
        releasePlayer()
        ivPreview = null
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
        private const val ARG_HAS_AUDIO = "has_audio"
        private const val MAX_WINDOW_SECONDS = 10f

        fun newInstance(
            durationMs: Long,
            startMs: Long,
            endMs: Long,
            videoPath: String,
            hasAudio: Boolean
        ): VideoTrimSheet {
            return VideoTrimSheet().apply {
                arguments = Bundle().apply {
                    putLong(ARG_DURATION_MS, durationMs)
                    putLong(ARG_START_MS, startMs)
                    putLong(ARG_END_MS, endMs)
                    putString(ARG_VIDEO_PATH, videoPath)
                    putBoolean(ARG_HAS_AUDIO, hasAudio)
                }
            }
        }
    }
}