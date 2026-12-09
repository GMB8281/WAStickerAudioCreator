package com.marinov.wastickeraudiocreator.ui

import android.app.Activity
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.button.MaterialButton
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.marinov.wastickeraudiocreator.R
import com.marinov.wastickeraudiocreator.stickers.MediaCache
import com.marinov.wastickeraudiocreator.stickers.Sticker
import kotlinx.coroutines.launch
import org.json.JSONObject

class CreateStickerSheet : BottomSheetDialogFragment() {

    interface StickerReceiver {
        fun onStickerCreated(sticker: Sticker)
    }

    private val workflow: CreateStickerViewModel by viewModels()

    private lateinit var stepChooseMedia: View
    private lateinit var stepAskAudio: View
    private lateinit var stepConverting: View
    private lateinit var tvConvertLabel: TextView
    private lateinit var progressConvert: LinearProgressIndicator

    private val pickMedia =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            uri?.let { workflow.importMedia(requireContext().applicationContext, it) }
        }

    private val pickAudio =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            uri?.let { workflow.importAudio(requireContext().applicationContext, it) }
        }

    private val editorLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val appCtx = requireContext().applicationContext
            if (result.resultCode == Activity.RESULT_OK) {
                val json = result.data?.getStringExtra(StickerEditorActivity.EXTRA_STICKER)
                if (json != null) {
                    runCatching { Sticker.fromJson(JSONObject(json)) }
                        .onSuccess { sticker ->
                            (requireActivity() as? StickerReceiver)?.onStickerCreated(sticker)
                        }
                        .onFailure { requireContext().toast(it.message ?: getString(R.string.conversion_failed)) }
                }
            }

            // The editor flow has ended. Remove temporary import/export files.
            workflow.clearFlow()
            MediaCache.purgeLater(appCtx)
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
            workflow.continueWithoutAudio()
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                workflow.state.collect(::renderState)
            }
        }
    }

    private fun renderState(state: CreateStickerViewModel.UiState) {
        if (!isAdded || view == null) return

        val activeStep = when (state.step) {
            CreateStickerViewModel.Step.CHOOSE_MEDIA -> stepChooseMedia
            CreateStickerViewModel.Step.CONVERTING -> stepConverting
            CreateStickerViewModel.Step.ASK_AUDIO -> stepAskAudio
        }
        showStep(activeStep)

        if (state.step == CreateStickerViewModel.Step.CONVERTING) {
            tvConvertLabel.setText(state.labelRes)
            progressConvert.isIndeterminate = state.indeterminate
            if (!state.indeterminate) {
                progressConvert.setProgressCompat(state.progress.coerceIn(0, 100), false)
            }
        }

        state.errorMessage?.let { message ->
            requireContext().toast(message)
            workflow.consumeError(state.errorToken)
        }

        state.editorRequest?.let { request ->
            workflow.consumeEditorRequest(request.token)
            editorLauncher.launch(
                StickerEditorActivity.intent(
                    requireContext(),
                    request.webpPath,
                    request.opusPath,
                    request.videoPath,
                    request.videoDurationMs,
                    request.videoHasAudio,
                    request.windowStartMs,
                    request.windowEndMs
                )
            )
        }
    }

    private fun showStep(step: View) {
        for (candidate in listOf(stepChooseMedia, stepAskAudio, stepConverting)) {
            candidate.visibility = if (candidate === step) View.VISIBLE else View.GONE
        }
    }

    override fun onCancel(dialog: android.content.DialogInterface) {
        workflow.clearFlow()
        context?.applicationContext?.let { MediaCache.purgeLater(it) }
        super.onCancel(dialog)
    }

    companion object {
        const val TAG = "create_sticker"
    }
}
