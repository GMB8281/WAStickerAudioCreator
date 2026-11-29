package com.marinov.wastickeraudiocreator.ui

import android.app.Activity
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.button.MaterialButton
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.marinov.wastickeraudiocreator.R
import com.marinov.wastickeraudiocreator.stickers.MediaConverter
import com.marinov.wastickeraudiocreator.stickers.MediaUtils
import com.marinov.wastickeraudiocreator.stickers.Sticker
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import kotlin.math.min

class CreateStickerSheet : BottomSheetDialogFragment() {

    interface StickerReceiver {
        fun onStickerCreated(sticker: Sticker)
    }

    private var pendingWebp: File? = null
    private var pendingVideo: File? = null
    private var pendingVideoDuration = 0L
    private var pendingVideoHasAudio = false
    private var pendingWindowStart = 0L
    private var pendingWindowEnd = 0L

    private lateinit var stepChooseMedia: View
    private lateinit var stepAskAudio: View
    private lateinit var stepConverting: View
    private lateinit var tvConvertLabel: TextView
    private lateinit var progressConvert: LinearProgressIndicator

    private val main = Handler(Looper.getMainLooper())
    private var job: Job? = null

    private val pickMedia =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            uri?.let { handleMedia(it) }
        }

    private val pickAudio =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            uri?.let { handleAudioPick(it) }
        }

    private val editorLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == Activity.RESULT_OK) {
                val json = result.data?.getStringExtra(StickerEditorActivity.EXTRA_STICKER)
                if (json != null) {
                    val st = Sticker.fromJson(JSONObject(json))
                    (requireActivity() as? StickerReceiver)?.onStickerCreated(st)
                    dismissAllowingStateLoss()
                    return@registerForActivityResult
                }
            }
            // Back / cancelled in the editor: the whole creation flow closes,
            // never leaving the media-picker or conversion sheet behind.
            job?.cancel()
            dismissAllowingStateLoss()
        }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = inflater.inflate(R.layout.sheet_create_sticker, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        stepChooseMedia = view.findViewById(R.id.step_choose_media)
        stepAskAudio = view.findViewById(R.id.step_ask_audio)
        stepConverting = view.findViewById(R.id.step_converting)
        tvConvertLabel = view.findViewById(R.id.tv_convert_label)
        progressConvert = view.findViewById(R.id.progress_convert)

        view.findViewById<MaterialButton>(R.id.btn_choose_media).setOnClickListener {
            pickMedia.launch(arrayOf("*/*"))
        }
        view.findViewById<MaterialButton>(R.id.btn_audio_yes).setOnClickListener {
            pickAudio.launch(arrayOf("audio/*", "application/ogg", "application/octet-stream"))
        }
        view.findViewById<MaterialButton>(R.id.btn_audio_no).setOnClickListener {
            openEditor(null)
        }
    }

    private fun showStep(step: View) {
        for (s in listOf(stepChooseMedia, stepAskAudio, stepConverting)) {
            s.visibility = if (s === step) View.VISIBLE else View.GONE
        }
    }

    private fun progress(p: Int) {
        main.post {
            if (!isAdded || view == null) return@post
            progressConvert.isIndeterminate = false
            progressConvert.setProgressCompat(p.coerceIn(0, 100), true)
        }
    }

    private fun label(resId: Int) {
        main.post {
            if (!isAdded || view == null) return@post
            tvConvertLabel.setText(resId)
        }
    }

    private fun fail(msg: String) {
        main.post {
            if (!isAdded) return@post
            context?.toast(msg)
            showStep(stepChooseMedia)
        }
    }

    private fun beginConversion(labelRes: Int) {
        showStep(stepConverting)
        progressConvert.isIndeterminate = true
        tvConvertLabel.setText(labelRes)
    }

    private fun handleMedia(uri: Uri) {
        val ctx = requireContext().applicationContext
        beginConversion(R.string.converting)
        job?.cancel()
        job = lifecycleScope.launch {
            try {
                val probe = MediaConverter.probe(ctx, uri)
                when (probe.kind) {
                    MediaConverter.Kind.WEBP -> {
                        val bytes = probe.file.readBytes()
                        if (!MediaUtils.parseWebp(bytes).valid) {
                            probe.file.delete()
                            fail(getString(R.string.only_webp))
                            return@launch
                        }
                        pendingWebp = probe.file
                        pendingVideo = null
                        pendingVideoDuration = 0L
                        pendingVideoHasAudio = false
                        showStep(stepAskAudio)
                    }
                    MediaConverter.Kind.IMAGE -> {
                        label(R.string.converting_image)
                        val webp = MediaConverter.convertImage(ctx, probe.file) { progress(it) }
                        probe.file.delete()
                        pendingWebp = webp
                        pendingVideo = null
                        pendingVideoDuration = 0L
                        pendingVideoHasAudio = false
                        showStep(stepAskAudio)
                    }
                    MediaConverter.Kind.VIDEO -> {
                        label(R.string.converting_video)
                        val dur = probe.durationMs
                        val end = if (dur > 0) min(dur, MediaConverter.MAX_WINDOW_MS)
                        else MediaConverter.MAX_WINDOW_MS
                        val conv = MediaConverter.convertVideo(
                            ctx, probe.file, 0, end, probe.hasAudio
                        ) { progress(it) }
                        pendingWebp = conv.webp
                        pendingVideo = probe.file
                        pendingVideoDuration = dur
                        pendingVideoHasAudio = probe.hasAudio
                        pendingWindowStart = conv.startMs
                        pendingWindowEnd = conv.endMs
                        if (probe.hasAudio && conv.opus != null) {
                            openEditor(conv.opus)
                        } else {
                            showStep(stepAskAudio)
                        }
                    }
                    MediaConverter.Kind.AUDIO, MediaConverter.Kind.OPUS -> {
                        probe.file.delete()
                        fail(getString(R.string.audio_needs_media))
                    }
                    MediaConverter.Kind.UNKNOWN -> {
                        probe.file.delete()
                        fail(getString(R.string.unsupported_format))
                    }
                }
            } catch (e: Exception) {
                fail(e.message ?: getString(R.string.conversion_failed))
            }
        }
    }

    private fun handleAudioPick(uri: Uri) {
        val ctx = requireContext().applicationContext
        if (pendingWebp == null) {
            showStep(stepChooseMedia)
            return
        }
        beginConversion(R.string.converting_audio)
        job?.cancel()
        job = lifecycleScope.launch {
            try {
                val probe = MediaConverter.probe(ctx, uri)
                val opus = when (probe.kind) {
                    MediaConverter.Kind.OPUS,
                    MediaConverter.Kind.AUDIO,
                    MediaConverter.Kind.VIDEO ->
                        MediaConverter.convertAudio(ctx, probe.file) { progress(it) }
                    else -> {
                        probe.file.delete()
                        fail(getString(R.string.unsupported_format))
                        return@launch
                    }
                }
                if (opus !== probe.file) probe.file.delete()
                openEditor(opus)
            } catch (e: Exception) {
                fail(e.message ?: getString(R.string.conversion_failed))
            }
        }
    }

    private fun openEditor(opus: File?) {
        val webp = pendingWebp ?: return
        editorLauncher.launch(
            StickerEditorActivity.intent(
                requireContext(),
                webp.absolutePath,
                opus?.absolutePath,
                pendingVideo?.absolutePath,
                pendingVideoDuration,
                pendingVideoHasAudio,
                pendingWindowStart,
                pendingWindowEnd
            )
        )
    }

    override fun onDestroyView() {
        job?.cancel()
        main.removeCallbacksAndMessages(null)
        super.onDestroyView()
    }
}