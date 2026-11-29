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
import androidx.lifecycle.lifecycleScope
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import com.marinov.wastickeraudiocreator.R
import com.marinov.wastickeraudiocreator.stickers.AnimatedWebp
import com.marinov.wastickeraudiocreator.stickers.MediaConverter
import com.marinov.wastickeraudiocreator.stickers.MediaUtils
import com.marinov.wastickeraudiocreator.stickers.OpusTrimmer
import com.marinov.wastickeraudiocreator.ui.canvas.CanvasMode
import com.marinov.wastickeraudiocreator.ui.canvas.CanvasOp
import com.marinov.wastickeraudiocreator.ui.canvas.StickerCanvasView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class StickerEditorActivity : AppCompatActivity(),
    AudioTrimSheet.Listener, VideoTrimSheet.Listener {

    private lateinit var canvas: StickerCanvasView
    private lateinit var btnMove: MaterialButton
    private lateinit var btnDraw: MaterialButton
    private lateinit var btnText: MaterialButton
    private lateinit var btnColor: MaterialButton
    private lateinit var btnAudioToggle: MaterialButton
    private lateinit var btnAudioTrim: MaterialButton
    private lateinit var btnVideoTrim: MaterialButton
    private lateinit var btnPrimary: MaterialButton
    private lateinit var etTextEntry: EditText

    private lateinit var sourceFile: File
    private lateinit var sourceBytes: ByteArray
    private lateinit var info: MediaUtils.WebpInfo

    /** ALWAYS the original, untrimmed audio. The window lives in audioStart/EndMs. */
    private var opusFile: File? = null
    private var audioEnabled = false
    private var audioStartMs: Long? = null
    private var audioEndMs: Long? = null

    // Video source (unified video+audio trimming, always from the original file).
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
        Color.WHITE,
        Color.BLACK,
        0xFFFF5252.toInt(),
        0xFFFFAB40.toInt(),
        0xFFFFFF00.toInt(),
        0xFF69F0AE.toInt(),
        0xFF40C4FF.toInt(),
        0xFFE040FB.toInt()
    )

    private val pickOpus =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                if (exporting) return@registerForActivityResult
                exporting = true
                btnPrimary.isEnabled = false
                progressSheet = ProgressSheet.newInstance(getString(R.string.converting_audio))
                progressSheet?.show(supportFragmentManager, ProgressSheet.TAG)
                lifecycleScope.launch {
                    try {
                        val probe = MediaConverter.probe(this@StickerEditorActivity, uri)
                        val file = when (probe.kind) {
                            MediaConverter.Kind.OPUS,
                            MediaConverter.Kind.AUDIO,
                            MediaConverter.Kind.VIDEO ->
                                MediaConverter.convertAudio(this@StickerEditorActivity, probe.file) {}
                            else -> {
                                probe.file.delete()
                                throw IllegalStateException(getString(R.string.unsupported_format))
                            }
                        }
                        if (file !== probe.file) probe.file.delete()
                        opusFile = file
                        audioEnabled = true
                        audioFromVideo = false
                        audioStartMs = null
                        audioEndMs = null
                        updateAudioIcon()
                        toast(R.string.audio_attached)
                        openAudioTrim()
                    } catch (e: Exception) {
                        toast(e.message ?: getString(R.string.conversion_failed))
                    } finally {
                        exporting = false
                        btnPrimary.isEnabled = true
                        progressSheet?.dismissAllowingStateLoss()
                        progressSheet = null
                    }
                }
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_sticker_editor)

        canvas = findViewById(R.id.canvas)
        btnMove = findViewById(R.id.btn_move)
        btnDraw = findViewById(R.id.btn_draw)
        btnText = findViewById(R.id.btn_text)
        btnColor = findViewById(R.id.btn_color)
        btnAudioToggle = findViewById(R.id.btn_audio_toggle)
        btnAudioTrim = findViewById(R.id.btn_audio_trim)
        btnVideoTrim = findViewById(R.id.btn_video_trim)
        btnPrimary = findViewById(R.id.btn_primary)
        etTextEntry = findViewById(R.id.et_text_entry)
        val btnUndo = findViewById<MaterialButton>(R.id.btn_undo)
        val btnAudioAttach = findViewById<MaterialButton>(R.id.btn_audio_attach)

        val webpPath = intent.getStringExtra(EXTRA_WEBP)
        if (webpPath == null) {
            cancelAndFinish()
            return
        }
        sourceFile = File(webpPath)
        sourceBytes = runCatching { sourceFile.readBytes() }.getOrElse {
            cancelAndFinish()
            return
        }
        info = MediaUtils.parseWebp(sourceBytes)
        if (!info.valid) {
            toast(R.string.only_webp)
            cancelAndFinish()
            return
        }

        intent.getStringExtra(EXTRA_OPUS)?.let { path ->
            val f = File(path)
            if (f.exists()) {
                opusFile = f
                audioEnabled = true
            }
        }
        intent.getStringExtra(EXTRA_VIDEO)?.let { path ->
            val f = File(path)
            if (f.exists()) videoFile = f
        }
        videoDurationMs = intent.getLongExtra(EXTRA_VIDEO_DURATION, 0L)
        videoHasAudio = intent.getBooleanExtra(EXTRA_VIDEO_HAS_AUDIO, false)
        windowStartMs = intent.getLongExtra(EXTRA_WINDOW_START, 0L)
        windowEndMs = intent.getLongExtra(EXTRA_WINDOW_END, MediaConverter.MAX_WINDOW_MS)
        audioFromVideo = videoFile != null && opusFile != null

        val toolbar = findViewById<MaterialToolbar>(R.id.toolbar)
        toolbar.title = getString(R.string.edit_sticker)
        toolbar.setNavigationIcon(R.drawable.ic_back)
        toolbar.setNavigationContentDescription(R.string.cd_back)
        toolbar.setNavigationOnClickListener {
            if (textEntryVisible) commitTextEntry() else cancelAndFinish()
        }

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

        canvas.onEditTextListener = { op -> openTextEntry(op) }
        canvas.onBackgroundTapped = {
            if (textEntryVisible) commitTextEntry()
        }

        etTextEntry.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                commitTextEntry()
                true
            } else {
                false
            }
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
            if (textEntryVisible) {
                commitTextEntry()
            } else {
                openTextEntry(canvas.getSelectedText())
            }
        }
        btnUndo.setOnClickListener {
            if (textEntryVisible) commitTextEntry()
            canvas.undo()
        }
        btnColor.setOnClickListener {
            colorIndex = (colorIndex + 1) % palette.size
            val color = palette[colorIndex]
            canvas.setColor(color)
            editingText?.color = color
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

        selectMode(btnMove)
        updateAudioIcon()
        btnPrimary.setText(R.string.create_sticker)
        btnPrimary.setOnClickListener { createSticker() }
    }

    /** Back always reports CANCELED so the creation sheet closes itself. */
    private fun cancelAndFinish() {
        setResult(RESULT_CANCELED)
        finish()
    }

    private fun selectMode(selected: MaterialButton) {
        for (b in listOf(btnMove, btnDraw, btnText)) {
            val sel = b == selected
            val bgAttr = if (sel) {
                androidx.appcompat.R.attr.colorPrimary
            } else {
                com.google.android.material.R.attr.colorSecondaryContainer
            }
            val fgAttr = if (sel) {
                com.google.android.material.R.attr.colorOnPrimary
            } else {
                com.google.android.material.R.attr.colorOnSecondaryContainer
            }
            b.backgroundTintList = ColorStateList.valueOf(MaterialColors.getColor(b, bgAttr))
            b.iconTint = ColorStateList.valueOf(MaterialColors.getColor(b, fgAttr))
        }
    }

    private fun updateAudioIcon() {
        btnAudioToggle.setIconResource(
            if (audioEnabled && opusFile != null) R.drawable.ic_audio else R.drawable.ic_audio_off
        )
        // Unified cut: audio coming from the video is trimmed by the video timeline.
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
        if (durationMs <= 0) {
            toast(R.string.invalid_image)
            return
        }
        AudioTrimSheet.newInstance(
            durationMs,
            file.absolutePath,
            audioStartMs ?: 0L,
            audioEndMs ?: 0L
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
        if (videoDurationMs <= 0) {
            toast(R.string.conversion_failed)
            return
        }
        if (exporting) return
        VideoTrimSheet.newInstance(videoDurationMs, windowStartMs, windowEndMs, video.absolutePath)
            .show(supportFragmentManager, VideoTrimSheet.TAG)
    }

    override fun onVideoTrimSelected(startMs: Long, endMs: Long) {
        applyVideoWindow(startMs, endMs)
    }

    private fun applyVideoWindow(startMs: Long, endMs: Long) {
        val video = videoFile ?: return
        if (exporting) return
        if (startMs == windowStartMs && endMs == windowEndMs) return
        exporting = true
        btnPrimary.isEnabled = false
        progressSheet = ProgressSheet.newInstance(
            getString(R.string.converting),
            getString(R.string.trimming_video)
        )
        progressSheet?.show(supportFragmentManager, ProgressSheet.TAG)
        lifecycleScope.launch {
            try {
                val includeAudio = videoHasAudio && audioFromVideo
                // ALWAYS from the original video, never from the previous cut.
                val conv = MediaConverter.convertVideo(
                    this@StickerEditorActivity, video, startMs, endMs, includeAudio
                ) {}
                sourceFile = conv.webp
                sourceBytes = conv.webp.readBytes()
                info = MediaUtils.parseWebp(sourceBytes)
                if (info.animated) {
                    val anim = MediaUtils.decodeAnimatedDrawable(sourceBytes)
                    canvas.setAnimatedSource(anim, info.width, info.height)
                    if (anim == null) toast(R.string.preview_unavailable)
                } else {
                    val bmp = MediaUtils.decodeFirstFrame(sourceBytes)
                    if (bmp != null) canvas.setStaticSource(bmp)
                }
                if (includeAudio) {
                    opusFile = conv.opus
                    audioEnabled = audioEnabled && conv.opus != null
                    // The new opus already IS the window: no extra audio trim.
                    audioStartMs = null
                    audioEndMs = null
                }
                windowStartMs = conv.startMs
                windowEndMs = conv.endMs
                updateAudioIcon()
                toast(R.string.video_trim_applied)
            } catch (e: Exception) {
                toast(e.message ?: getString(R.string.conversion_failed))
            } finally {
                exporting = false
                btnPrimary.isEnabled = true
                progressSheet?.dismissAllowingStateLoss()
                progressSheet = null
            }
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
            if (text.isEmpty()) {
                canvas.removeText(editing)
            } else {
                editing.text = text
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
            val k = canvas.width / 512f
            etTextEntry.setTextSize(TypedValue.COMPLEX_UNIT_PX, op.size * k)
        } else {
            etTextEntry.textSize = 32f
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (textEntryVisible) {
            commitTextEntry()
        } else {
            cancelAndFinish()
        }
    }

    // ------------------------------------------------------------------
    // Export
    // ------------------------------------------------------------------

    /**
     * Single source of truth for the final audio: applies the CURRENT window
     * to the ORIGINAL opus (native, no re-encode). Returns the same instance
     * when nothing needs to be cut, so callers can detect a pristine audio.
     */
    private suspend fun resolveFinalAudio(src: File?): File? {
        if (src == null) return null
        return withContext(Dispatchers.IO) {
            val bytes = runCatching { src.readBytes() }.getOrNull() ?: return@withContext null
            val total = MediaUtils.opusDurationMs(bytes)
            if (total <= 0) return@withContext src
            val start = (audioStartMs ?: 0L).coerceIn(0L, total - 1)
            val end = (audioEndMs ?: total).coerceIn(start + 1, total)
            val tooLong = (end - start) > MediaConverter.MAX_WINDOW_MS
            if (start == 0L && end == total && !tooLong) return@withContext src
            OpusTrimmer.trim(this@StickerEditorActivity, src, start, end)
        }
    }

    private fun createSticker() {
        if (exporting) return
        exporting = true
        btnPrimary.isEnabled = false
        progressSheet = ProgressSheet.newInstance(
            title = getString(R.string.creating_sticker),
            subtitle = getString(R.string.exporting_media)
        )
        progressSheet?.show(supportFragmentManager, ProgressSheet.TAG)
        lifecycleScope.launch {
            try {
                val animated = info.animated
                val enabledOpus = opusFile?.takeIf { audioEnabled }
                // Applied to BOTH the static and the animated path.
                val finalOpus = resolveFinalAudio(enabledOpus)
                val audioUntouched = finalOpus == null || finalOpus === enabledOpus

                val finalWebpBytes: ByteArray
                if (animated) {
                    val pristine = !canvas.imageEdited() &&
                            info.width == 512 &&
                            info.height == 512 &&
                            (finalOpus == null || (audioFromVideo && audioUntouched))
                    if (pristine) {
                        finalWebpBytes = sourceBytes
                    } else {
                        val overlay = canvas.exportOverlay()
                        val matrix = canvas.baseTransform512()
                        val result = AnimatedWebp.export(
                            context = this@StickerEditorActivity,
                            source = sourceFile,
                            overlay = overlay,
                            matrix = matrix,
                            opusFile = finalOpus,
                            audioStartMs = null,   // already resolved above
                            audioEndMs = null
                        )
                        finalWebpBytes = result.webpBytes
                    }
                } else {
                    val bmp = canvas.export()
                    finalWebpBytes = withContext(Dispatchers.IO) { MediaUtils.exportWebp(bmp) }
                }

                val st = withContext(Dispatchers.IO) {
                    MediaUtils.finalizeSticker(
                        context = this@StickerEditorActivity,
                        webpBytes = finalWebpBytes,
                        animated = animated,
                        opus = finalOpus
                    )
                }
                setResult(RESULT_OK, Intent().putExtra(EXTRA_STICKER, st.toJson().toString()))
                finish()
            } catch (e: Exception) {
                toast(e.message ?: "export failed")
                exporting = false
                btnPrimary.isEnabled = true
            } finally {
                progressSheet?.dismissAllowingStateLoss()
                progressSheet = null
            }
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