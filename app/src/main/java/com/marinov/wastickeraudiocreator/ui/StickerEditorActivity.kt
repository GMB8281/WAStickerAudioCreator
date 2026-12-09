package com.marinov.wastickeraudiocreator.ui

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Bundle
import android.util.TypedValue
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import com.marinov.wastickeraudiocreator.R
import com.marinov.wastickeraudiocreator.stickers.MediaConverter
import com.marinov.wastickeraudiocreator.stickers.MediaUtils
import com.marinov.wastickeraudiocreator.ui.canvas.CanvasMode
import com.marinov.wastickeraudiocreator.ui.canvas.CanvasOp
import com.marinov.wastickeraudiocreator.ui.canvas.StickerCanvasView
import kotlinx.coroutines.launch
import java.io.File

class StickerEditorActivity : AppCompatActivity(),
    AudioTrimSheet.Listener, VideoTrimSheet.Listener {

    private lateinit var canvas: StickerCanvasView
    private lateinit var btnMove: MaterialButton
    private lateinit var btnDraw: MaterialButton
    private lateinit var btnText: MaterialButton
    private lateinit var btnColor: MaterialButton
    private lateinit var btnUndo: MaterialButton
    private lateinit var btnAudioToggle: MaterialButton
    private lateinit var btnAudioTrim: MaterialButton
    private lateinit var btnVideoTrim: MaterialButton
    private lateinit var btnPrimary: MaterialButton
    private lateinit var etTextEntry: EditText

    private val editorViewModel: StickerEditorViewModel by viewModels()

    private lateinit var sourceFile: File
    private lateinit var sourceBytes: ByteArray
    private lateinit var info: MediaUtils.WebpInfo

    /** ALWAYS the original, untrimmed audio. The window lives in audioStart/EndMs. */
    private var opusFile: File? = null
    private var audioEnabled = false
    private var audioStartMs: Long? = null
    private var audioEndMs: Long? = null

    private var videoFile: File? = null
    private var videoDurationMs = 0L
    private var videoHasAudio = false
    private var windowStartMs = 0L
    private var windowEndMs = MediaConverter.MAX_WINDOW_MS
    private var audioFromVideo = false

    private var colorIndex = 0
    private var exporting = false
    private var textEntryVisible = false
    private var editingText: CanvasOp.Text? = null
    private var progressSheet: ProgressSheet? = null

    private val palette = intArrayOf(
        Color.WHITE, Color.BLACK,
        0xFFFF5252.toInt(), 0xFFFFAB40.toInt(), 0xFFFFFF00.toInt(),
        0xFF69F0AE.toInt(), 0xFF40C4FF.toInt(), 0xFFE040FB.toInt()
    )

    private val pickOpus =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null && !editorViewModel.state.value.running) {
                editorViewModel.attachAudio(applicationContext, uri)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_sticker_editor)

        progressSheet = supportFragmentManager.findFragmentByTag(ProgressSheet.TAG) as? ProgressSheet

        canvas = findViewById(R.id.canvas)
        btnMove = findViewById(R.id.btn_move)
        btnDraw = findViewById(R.id.btn_draw)
        btnText = findViewById(R.id.btn_text)
        btnColor = findViewById(R.id.btn_color)
        btnUndo = findViewById(R.id.btn_undo)
        btnAudioToggle = findViewById(R.id.btn_audio_toggle)
        btnAudioTrim = findViewById(R.id.btn_audio_trim)
        btnVideoTrim = findViewById(R.id.btn_video_trim)
        btnPrimary = findViewById(R.id.btn_primary)
        etTextEntry = findViewById(R.id.et_text_entry)
        val btnAudioAttach = findViewById<MaterialButton>(R.id.btn_audio_attach)

        val webpPath = savedInstanceState?.getString(STATE_SOURCE)
            ?: intent.getStringExtra(EXTRA_WEBP)
        if (webpPath == null) { cancelAndFinish(); return }
        sourceFile = File(webpPath)
        sourceBytes = runCatching { sourceFile.readBytes() }.getOrElse { cancelAndFinish(); return }
        info = MediaUtils.parseWebp(sourceBytes)
        if (!info.valid) {
            toast(R.string.only_webp)
            cancelAndFinish()
            return
        }

        val opusPath = savedInstanceState?.getString(STATE_OPUS)
            ?: intent.getStringExtra(EXTRA_OPUS)
        opusPath?.let { path ->
            val f = File(path)
            if (f.exists()) {
                opusFile = f
                audioEnabled = savedInstanceState?.getBoolean(STATE_AUDIO_ENABLED) ?: true
            }
        }
        val videoPath = savedInstanceState?.getString(STATE_VIDEO)
            ?: intent.getStringExtra(EXTRA_VIDEO)
        videoPath?.let { path ->
            val f = File(path)
            if (f.exists()) videoFile = f
        }
        videoDurationMs = savedInstanceState?.getLong(STATE_VIDEO_DURATION)
            ?: intent.getLongExtra(EXTRA_VIDEO_DURATION, 0L)
        videoHasAudio = savedInstanceState?.getBoolean(STATE_VIDEO_HAS_AUDIO)
            ?: intent.getBooleanExtra(EXTRA_VIDEO_HAS_AUDIO, false)
        windowStartMs = savedInstanceState?.getLong(STATE_WINDOW_START)
            ?: intent.getLongExtra(EXTRA_WINDOW_START, 0L)
        windowEndMs = savedInstanceState?.getLong(STATE_WINDOW_END)
            ?: intent.getLongExtra(EXTRA_WINDOW_END, MediaConverter.MAX_WINDOW_MS)
        audioFromVideo = savedInstanceState?.getBoolean(STATE_AUDIO_FROM_VIDEO)
            ?: (videoFile != null && opusFile != null)
        audioStartMs = savedInstanceState?.takeIf { it.containsKey(STATE_AUDIO_START) }
            ?.getLong(STATE_AUDIO_START)
        audioEndMs = savedInstanceState?.takeIf { it.containsKey(STATE_AUDIO_END) }
            ?.getLong(STATE_AUDIO_END)
        colorIndex = savedInstanceState?.getInt(STATE_COLOR_INDEX) ?: 0

        val toolbar = findViewById<MaterialToolbar>(R.id.toolbar)
        toolbar.title = getString(R.string.edit_sticker)
        toolbar.setNavigationIcon(R.drawable.ic_back)
        toolbar.setNavigationContentDescription(R.string.cd_back)
        toolbar.setNavigationOnClickListener {
            if (textEntryVisible) commitTextEntry() else cancelAndFinish()
        }

        canvas.onHistoryChanged = { btnUndo.isEnabled = canvas.canUndo() }
        btnUndo.isEnabled = false

        if (info.animated) {
            val anim = MediaUtils.decodeAnimatedDrawable(sourceBytes)
            canvas.setAnimatedSource(anim, info.width, info.height)
            if (anim == null) toast(R.string.preview_unavailable)
        } else {
            val bmp = MediaUtils.decodeFirstFrame(sourceBytes)
            if (bmp == null) {
                toast(R.string.invalid_image)
                cancelAndFinish()
                return
            }
            canvas.setStaticSource(bmp)
        }
        val canvasState = editorViewModel.takeCanvasState()
            ?: savedInstanceState?.getBundle(STATE_CANVAS)
        canvasState?.let(canvas::restoreCanvasState)

        canvas.onEditTextListener = { op -> openTextEntry(op) }
        canvas.onBackgroundTapped = { if (textEntryVisible) commitTextEntry() }

        etTextEntry.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) { commitTextEntry(); true } else false
        }

        btnMove.setOnClickListener {
            if (textEntryVisible) commitTextEntry()
            canvas.mode = CanvasMode.INTERACT
            selectMode(btnMove)
        }
        btnDraw.setOnClickListener {
            if (textEntryVisible) commitTextEntry()
            canvas.mode = CanvasMode.DRAW
            selectMode(btnDraw)
        }
        btnText.setOnClickListener {
            if (textEntryVisible) commitTextEntry() else openTextEntry(canvas.getSelectedText())
        }
        btnUndo.setOnClickListener {
            if (textEntryVisible) commitTextEntry()
            canvas.undo()
        }
        btnColor.setOnClickListener {
            colorIndex = (colorIndex + 1) % palette.size
            val color = palette[colorIndex]
            canvas.setColor(color)
            if (textEntryVisible) etTextEntry.setTextColor(color)
            btnColor.iconTint = ColorStateList.valueOf(color)
        }
        btnAudioToggle.setOnClickListener {
            if (opusFile == null) {
                toast(R.string.no_audio_attached)
            } else {
                audioEnabled = !audioEnabled
                updateAudioIcon()
                toast(if (audioEnabled) R.string.audio_on else R.string.audio_off)
            }
        }
        btnAudioAttach.setOnClickListener {
            pickOpus.launch(arrayOf("audio/*", "application/ogg", "application/octet-stream"))
        }
        btnAudioTrim.setOnClickListener { openAudioTrim() }
        btnVideoTrim.setOnClickListener { openVideoTrim() }

        val selectedModeButton = when (canvas.mode) {
            CanvasMode.INTERACT -> btnMove
            CanvasMode.DRAW -> btnDraw
        }
        selectMode(selectedModeButton)
        btnColor.iconTint = ColorStateList.valueOf(canvas.currentColor)
        updateAudioIcon()
        btnPrimary.setText(R.string.create_sticker)
        btnPrimary.setOnClickListener { createSticker() }

        // Standalone audio (image + audio, or silent video + audio) arrives as
        // the WHOLE converted file: open the timeline immediately so the user
        // can place the 10 s window anywhere in it. Video-sourced audio is
        // already cut by the unified video window, so it is skipped.
        if (savedInstanceState == null && opusFile != null && !audioFromVideo) {
            openAudioTrim()
        }

        // The collector belongs to this Activity instance; the work itself
        // lives in StickerEditorViewModel and survives configuration changes.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                editorViewModel.state.collect(::renderEditorTask)
            }
        }
    }

    /** Back always reports CANCELED so the creation sheet closes itself. */
    private fun cancelAndFinish() {
        setResult(RESULT_CANCELED)
        finish()
    }

    private fun selectMode(selected: MaterialButton) {
        for (b in listOf(btnMove, btnDraw, btnText)) {
            val sel = b == selected
            val bgAttr = if (sel) androidx.appcompat.R.attr.colorPrimary
            else com.google.android.material.R.attr.colorSecondaryContainer
            val fgAttr = if (sel) com.google.android.material.R.attr.colorOnPrimary
            else com.google.android.material.R.attr.colorOnSecondaryContainer
            b.backgroundTintList = ColorStateList.valueOf(MaterialColors.getColor(b, bgAttr))
            b.iconTint = ColorStateList.valueOf(MaterialColors.getColor(b, fgAttr))
        }
    }

    private fun updateAudioIcon() {
        btnAudioToggle.setIconResource(
            if (audioEnabled && opusFile != null) R.drawable.ic_audio else R.drawable.ic_audio_off
        )
        btnAudioTrim.visibility =
            if (opusFile != null && !audioFromVideo) View.VISIBLE else View.GONE
        btnVideoTrim.visibility = if (videoFile != null) View.VISIBLE else View.GONE
    }

    // ------------------------------------------------------------------
    // Audio timeline (always absolute into the ORIGINAL opus)
    // ------------------------------------------------------------------

    private fun openAudioTrim() {
        val file = opusFile ?: return
        val bytes = runCatching { file.readBytes() }.getOrNull() ?: return
        val durationMs = MediaUtils.opusDurationMs(bytes)
        if (durationMs <= 0) { toast(R.string.invalid_image); return }
        AudioTrimSheet.newInstance(
            durationMs, file.absolutePath, audioStartMs ?: 0L, audioEndMs ?: 0L
        ).show(supportFragmentManager, AudioTrimSheet.TAG)
    }

    override fun onAudioTrimSelected(startMs: Long, endMs: Long) {
        audioStartMs = startMs
        audioEndMs = endMs
    }

    // ------------------------------------------------------------------
    // Video timeline (unified video + audio cut, re-encoded from the original)
    // ------------------------------------------------------------------

    private fun openVideoTrim() {
        val video = videoFile ?: return
        if (videoDurationMs <= 0) { toast(R.string.conversion_failed); return }
        if (exporting) return
        VideoTrimSheet.newInstance(videoDurationMs, windowStartMs, windowEndMs, video.absolutePath)
            .show(supportFragmentManager, VideoTrimSheet.TAG)
    }

    override fun onVideoTrimSelected(startMs: Long, endMs: Long) = applyVideoWindow(startMs, endMs)

    private fun applyVideoWindow(startMs: Long, endMs: Long) {
        val video = videoFile ?: return
        if (exporting || editorViewModel.state.value.running) return
        if (startMs == windowStartMs && endMs == windowEndMs) return

        val includeAudio = videoHasAudio && audioFromVideo
        editorViewModel.applyVideoWindow(
            applicationContext,
            video,
            startMs,
            endMs,
            includeAudio
        )
    }

    private fun renderEditorTask(state: StickerEditorViewModel.UiState) {
        exporting = state.running
        btnPrimary.isEnabled = !state.running

        if (state.running) {
            val existing = supportFragmentManager.findFragmentByTag(ProgressSheet.TAG)
            progressSheet = existing as? ProgressSheet
            if (progressSheet == null && !supportFragmentManager.isStateSaved) {
                progressSheet = ProgressSheet.newInstance(
                    state.title, state.subtitle, state.progress, state.indeterminate
                )
                progressSheet?.show(supportFragmentManager, ProgressSheet.TAG)
            }
            progressSheet?.update(
                state.title, state.subtitle, state.progress, state.indeterminate
            )
            return
        }

        val sheet = supportFragmentManager.findFragmentByTag(ProgressSheet.TAG) as? ProgressSheet
        sheet?.dismissAllowingStateLoss()
        progressSheet = null

        state.result?.let { result ->
            editorViewModel.consumeResult(state.resultToken)
            when (result) {
                is StickerEditorViewModel.Result.AudioAttached -> {
                    val file = File(result.opusPath)
                    if (file.exists()) {
                        opusFile = file
                        audioEnabled = true
                        audioFromVideo = false
                        audioStartMs = null
                        audioEndMs = null
                        updateAudioIcon()
                        toast(R.string.audio_attached)
                        openAudioTrim()
                    } else {
                        toast(R.string.conversion_failed)
                    }
                }

                is StickerEditorViewModel.Result.VideoWindowApplied -> {
                    val newWebp = File(result.webpPath)
                    if (!newWebp.exists()) {
                        toast(R.string.conversion_failed)
                        return@let
                    }
                    sourceFile = newWebp
                    sourceBytes = runCatching { newWebp.readBytes() }.getOrElse {
                        toast(R.string.conversion_failed)
                        return@let
                    }
                    info = MediaUtils.parseWebp(sourceBytes)
                    if (!info.valid) {
                        toast(R.string.conversion_failed)
                        return@let
                    }
                    if (info.animated) {
                        val anim = MediaUtils.decodeAnimatedDrawable(sourceBytes)
                        canvas.setAnimatedSource(anim, info.width, info.height)
                        if (anim == null) toast(R.string.preview_unavailable)
                    } else {
                        val bmp = MediaUtils.decodeFirstFrame(sourceBytes)
                        if (bmp != null) canvas.setStaticSource(bmp)
                    }
                    if (result.includeAudio) {
                        opusFile = result.opusPath?.let(::File)?.takeIf { it.exists() }
                        audioEnabled = audioEnabled && opusFile != null
                        audioStartMs = null
                        audioEndMs = null
                    }
                    windowStartMs = result.startMs
                    windowEndMs = result.endMs
                    audioFromVideo = result.includeAudio && opusFile != null
                    updateAudioIcon()
                    toast(R.string.video_trim_applied)
                }

                is StickerEditorViewModel.Result.StickerCreated -> {
                    setResult(RESULT_OK, Intent().putExtra(EXTRA_STICKER, result.stickerJson))
                    finish()
                }
            }
        }

        state.errorMessage?.let { message ->
            editorViewModel.consumeError(state.errorToken)
            toast(message)
        }
    }

    // ------------------------------------------------------------------
    // Inline text entry
    // ------------------------------------------------------------------

    private fun openTextEntry(op: CanvasOp.Text?) {
        if (textEntryVisible && editingText === op) {
            etTextEntry.requestFocus()
            etTextEntry.showKeyboard()
            return
        }
        if (textEntryVisible) commitTextEntry()
        editingText = op
        etTextEntry.setText(op?.text ?: "")
        etTextEntry.setTextColor(op?.color ?: canvas.currentColor)
        etTextEntry.visibility = View.VISIBLE
        textEntryVisible = true
        canvas.mode = CanvasMode.INTERACT
        selectMode(btnText)
        canvas.startEditingText(op)
        etTextEntry.post {
            updateTextEntrySize()
            etTextEntry.requestFocus()
            etTextEntry.showKeyboard()
        }
    }

    private fun commitTextEntry() {
        if (!textEntryVisible) return
        val text = etTextEntry.text.toString().trim()
        etTextEntry.hideKeyboard()
        etTextEntry.visibility = View.GONE
        textEntryVisible = false
        val editing = editingText
        editingText = null
        if (editing != null) {
            if (text.isEmpty()) canvas.removeText(editing)
            else {
                canvas.setText(editing, text)   // recorded in the undo history
                canvas.selectText(editing)
            }
        } else if (text.isNotEmpty()) {
            canvas.addTextCentered(text)
        }
        canvas.stopEditingText()
        canvas.mode = CanvasMode.INTERACT
        selectMode(btnMove)
        canvas.invalidate()
    }

    private fun updateTextEntrySize() {
        val op = editingText
        if (op != null && canvas.width > 0) {
            etTextEntry.setTextSize(TypedValue.COMPLEX_UNIT_PX, op.size * (canvas.width / 512f))
        } else {
            etTextEntry.textSize = 32f
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        super.onBackPressed()
        if (textEntryVisible) commitTextEntry() else cancelAndFinish()
    }

    // ------------------------------------------------------------------
    // Export
    // ------------------------------------------------------------------

    private fun createSticker() {
        if (exporting || editorViewModel.state.value.running) return
        if (textEntryVisible) commitTextEntry()

        val animated = info.animated
        val enabledOpus = opusFile?.takeIf { audioEnabled }
        val audioUntouched = enabledOpus == null ||
            ((audioStartMs ?: 0L) == 0L && audioEndMs == null)
        val pristine = !canvas.imageEdited() &&
            info.width == 512 &&
            info.height == 512 &&
            (enabledOpus == null || (audioFromVideo && audioUntouched))

        val overlay = if (animated && !pristine) canvas.exportOverlay() else null
        val bitmap = if (!animated) canvas.export() else null

        editorViewModel.createSticker(
            applicationContext,
            StickerEditorViewModel.ExportRequest(
                sourcePath = sourceFile.absolutePath,
                animated = animated,
                sourceWidth = info.width,
                sourceHeight = info.height,
                overlay = overlay,
                staticBitmap = bitmap,
                matrix512 = canvas.baseTransform512(),
                opusPath = enabledOpus?.absolutePath,
                audioEnabled = audioEnabled,
                audioFromVideo = audioFromVideo,
                audioStartMs = audioStartMs,
                audioEndMs = audioEndMs,
                pristine = pristine
            )
        )
    }

    override fun onSaveInstanceState(outState: Bundle) {
        // Commit an open inline text field before snapshotting the canvas.
        if (::canvas.isInitialized && textEntryVisible) {
            commitTextEntry()
        }
        super.onSaveInstanceState(outState)

        if (::canvas.isInitialized) {
            val fullCanvasState = canvas.saveCanvasState(includeHistory = true)
            editorViewModel.retainCanvasState(fullCanvasState)
            // A compact fallback keeps current edits if Android kills the
            // process. The in-memory ViewModel keeps the complete undo stack
            // for ordinary configuration changes without a large Bundle.
            outState.putBundle(STATE_CANVAS, canvas.saveCanvasState(includeHistory = false))
            outState.putString(STATE_SOURCE, sourceFile.absolutePath)
            outState.putString(STATE_OPUS, opusFile?.absolutePath)
            outState.putString(STATE_VIDEO, videoFile?.absolutePath)
            outState.putLong(STATE_VIDEO_DURATION, videoDurationMs)
            outState.putBoolean(STATE_VIDEO_HAS_AUDIO, videoHasAudio)
            outState.putLong(STATE_WINDOW_START, windowStartMs)
            outState.putLong(STATE_WINDOW_END, windowEndMs)
            outState.putBoolean(STATE_AUDIO_ENABLED, audioEnabled)
            outState.putBoolean(STATE_AUDIO_FROM_VIDEO, audioFromVideo)
            audioStartMs?.let { outState.putLong(STATE_AUDIO_START, it) }
            audioEndMs?.let { outState.putLong(STATE_AUDIO_END, it) }
            outState.putInt(STATE_COLOR_INDEX, colorIndex)
        }
    }

    companion object {
        private const val EXTRA_WEBP = "webp_path"
        private const val EXTRA_OPUS = "opus_path"
        private const val EXTRA_VIDEO = "video_path"
        private const val EXTRA_VIDEO_DURATION = "video_duration"
        private const val EXTRA_VIDEO_HAS_AUDIO = "video_has_audio"
        private const val EXTRA_WINDOW_START = "window_start"
        private const val EXTRA_WINDOW_END = "window_end"
        private const val STATE_CANVAS = "editor_canvas_state"
        private const val STATE_SOURCE = "editor_source_path"
        private const val STATE_OPUS = "editor_opus_path"
        private const val STATE_VIDEO = "editor_video_path"
        private const val STATE_VIDEO_DURATION = "editor_video_duration"
        private const val STATE_VIDEO_HAS_AUDIO = "editor_video_has_audio"
        private const val STATE_WINDOW_START = "editor_window_start"
        private const val STATE_WINDOW_END = "editor_window_end"
        private const val STATE_AUDIO_ENABLED = "editor_audio_enabled"
        private const val STATE_AUDIO_FROM_VIDEO = "editor_audio_from_video"
        private const val STATE_AUDIO_START = "editor_audio_start"
        private const val STATE_AUDIO_END = "editor_audio_end"
        private const val STATE_COLOR_INDEX = "editor_color_index"
        const val EXTRA_STICKER = "sticker"

        fun intent(
            ctx: Context,
            webpPath: String,
            opusPath: String?,
            videoPath: String? = null,
            videoDurationMs: Long = 0L,
            videoHasAudio: Boolean = false,
            windowStartMs: Long = 0L,
            windowEndMs: Long = 0L
        ): Intent =
            Intent(ctx, StickerEditorActivity::class.java)
                .putExtra(EXTRA_WEBP, webpPath)
                .putExtra(EXTRA_OPUS, opusPath)
                .putExtra(EXTRA_VIDEO, videoPath)
                .putExtra(EXTRA_VIDEO_DURATION, videoDurationMs)
                .putExtra(EXTRA_VIDEO_HAS_AUDIO, videoHasAudio)
                .putExtra(EXTRA_WINDOW_START, windowStartMs)
                .putExtra(EXTRA_WINDOW_END, windowEndMs)
    }
}