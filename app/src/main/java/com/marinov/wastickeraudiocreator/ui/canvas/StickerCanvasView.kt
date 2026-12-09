package com.marinov.wastickeraudiocreator.ui.canvas

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Bundle
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import android.graphics.PathMeasure
import kotlin.math.min
import kotlin.math.sin

/**
 * Sticker canvas with WhatsApp-like behavior:
 * - Touch target detection: moves/scaling applies to whatever is under the fingers.
 * - one finger move (media or text), two finger pinch zoom & rotation
 * - drawing mode
 * - full undo history: strokes, text add/edit/remove/color and EVERY media
 *   or text transform. Source swaps (video re-trim) and the audio mute toggle
 *   are intentionally NOT recorded.
 */
class StickerCanvasView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    // ------------------------------------------------------------------
    // Public API
    // ------------------------------------------------------------------

    var mode: CanvasMode = CanvasMode.INTERACT
        set(value) {
            field = value
            invalidate()
        }

    var currentColor: Int = Color.WHITE

    var onEditTextListener: ((CanvasOp.Text) -> Unit)? = null
    var onBackgroundTapped: (() -> Unit)? = null
    var onHistoryChanged: (() -> Unit)? = null

    var isAnimatedSource: Boolean = false
        private set

    val rect = RectF()

    // ------------------------------------------------------------------
    // Internal state (used by CanvasPainter / CanvasTouchHandler)
    // ------------------------------------------------------------------

    internal var bitmap: Bitmap? = null
    internal var animDrawable: Drawable? = null
    internal var srcW = 0
    internal var srcH = 0
    internal val baseMatrix = Matrix()
    internal val fitMatrix = Matrix()

    internal val ops = mutableListOf<CanvasOp>()
    internal var activeStroke: CanvasOp.Stroke? = null
    internal var selectedText: CanvasOp.Text? = null
    internal var textBeingEdited: CanvasOp.Text? = null
    internal var touchTarget: CanvasOp.Text? = null

    internal val lastTouch = PointF()
    internal var isMultiTouch = false
    internal var pointerId1 = -1
    internal var pointerId2 = -1
    internal var lastDistance = 0f
    internal var lastAngle = 0f
    internal val lastFocus = PointF()

    internal var gestureRecorded = false

    internal val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    internal val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.DEFAULT_BOLD
    }
    internal val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0x99FFFFFF.toInt()
        strokeWidth = 3f
        pathEffect = DashPathEffect(floatArrayOf(16f, 12f), 0f)
    }
    internal val selPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0xCCFFFFFF.toInt()
        strokeWidth = 2f
        pathEffect = DashPathEffect(floatArrayOf(10f, 8f), 0f)
    }
    internal val placeholderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xAAFFFFFF.toInt()
        textSize = 36f
        textAlign = Paint.Align.CENTER
    }

    internal val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onSingleTapUp(e: MotionEvent): Boolean {
                if (isMultiTouch) return false
                if (rect.width() <= 0) return false
                val p = toSticker(e.x, e.y)
                val hit = hitTest(p)
                if (hit != null) {
                    selectedText = hit
                    onEditTextListener?.invoke(hit)
                } else {
                    selectedText = null
                    onBackgroundTapped?.invoke()
                }
                return true
            }
        }
    )

    private val painter = CanvasPainter(this)
    private val touchHandler = CanvasTouchHandler(this)

    // ------------------------------------------------------------------
    // Undo history
    // ------------------------------------------------------------------

    private class Snapshot(val matrix512: FloatArray, val ops: List<CanvasOp>)

    private val history = mutableListOf<Snapshot>()
    private var pendingRestoreState: Bundle? = null
    private var restoredStateApplied = false

    fun canUndo(): Boolean = history.isNotEmpty()

    internal fun pushHistory() {
        history.add(Snapshot(baseTransform512(), cloneOps(ops)))
        if (history.size > MAX_HISTORY) history.removeAt(0)
        onHistoryChanged?.invoke()
    }

    internal fun clearHistory() {
        if (history.isEmpty()) return
        history.clear()
        onHistoryChanged?.invoke()
    }

    /** Called once per gesture, right before the first mutation. */
    internal fun beginGesture() {
        gestureRecorded = false
    }

    internal fun recordGesture() {
        if (!gestureRecorded) {
            pushHistory()
            gestureRecorded = true
        }
    }

    fun undo() {
        val s = history.removeLastOrNull() ?: return
        setBaseTransform512(s.matrix512)
        ops.clear()
        ops.addAll(s.ops)
        activeStroke = null
        selectedText = null
        textBeingEdited = null
        onHistoryChanged?.invoke()
        invalidate()
    }

    private fun cloneOps(src: List<CanvasOp>): List<CanvasOp> = src.map { op ->
        when (op) {
            is CanvasOp.Stroke -> CanvasOp.Stroke(Path(op.path), op.color, op.width)
            is CanvasOp.Text -> CanvasOp.Text(
                op.x, op.y, op.text, op.color, op.size, op.rotation
            )
        }
    }

    // ------------------------------------------------------------------
    // Source
    // ------------------------------------------------------------------

    internal fun hasSource(): Boolean = bitmap != null || animDrawable != null

    fun setStaticSource(b: Bitmap) {
        stopAnim()
        bitmap = b
        animDrawable = null
        isAnimatedSource = false
        restoredStateApplied = false
        srcW = b.width
        srcH = b.height
        clearHistory()          // media swap (trim) is not undoable
        post { recalculateFitKeepingRestoredState() }
    }

    /** [d] may be null on API < 28: export still works, only preview is missing. */
    fun setAnimatedSource(d: Drawable?, w: Int, h: Int) {
        stopAnim()
        bitmap = null
        animDrawable = d
        isAnimatedSource = true
        restoredStateApplied = false
        srcW = max(1, w)
        srcH = max(1, h)
        clearHistory()          // media swap (trim) is not undoable
        d?.let {
            it.setBounds(0, 0, srcW, srcH)
            it.callback = this
            if (Build.VERSION.SDK_INT >= 28 && it is AnimatedImageDrawable) it.start()
        }
        post { recalculateFitKeepingRestoredState() }
    }

    private fun stopAnim() {
        animDrawable?.let {
            if (Build.VERSION.SDK_INT >= 28 && it is AnimatedImageDrawable) it.stop()
            it.callback = null
        }
    }

    override fun invalidateDrawable(d: Drawable) = invalidate()

    override fun onDetachedFromWindow() {
        stopAnim()
        super.onDetachedFromWindow()
    }

    // ------------------------------------------------------------------
    // Public text API
    // ------------------------------------------------------------------

    fun addTextCentered(text: String) {
        pushHistory()
        val t = CanvasOp.Text(
            x = 256f, y = 256f, text = text,
            color = currentColor, size = 48f, rotation = 0f
        )
        ops.add(t)
        selectedText = t
        invalidate()
    }

    fun removeText(op: CanvasOp.Text) {
        if (!ops.contains(op)) return
        pushHistory()
        ops.remove(op)
        if (selectedText === op) selectedText = null
        if (textBeingEdited === op) textBeingEdited = null
        invalidate()
    }

    /** Commit of the inline text editor (recorded in the undo history). */
    fun setText(op: CanvasOp.Text, text: String) {
        if (op.text == text) return
        pushHistory()
        op.text = text
        invalidate()
    }

    fun selectText(op: CanvasOp.Text?) {
        selectedText = op
        invalidate()
    }

    fun getSelectedText(): CanvasOp.Text? = selectedText

    /**
     * Applies a color to the selected/edited text if there is one;
     * always updates currentColor for new text/drawing.
     */
    fun setColor(color: Int) {
        currentColor = color
        val target = textBeingEdited ?: selectedText
        if (target != null && target.color != color) {
            pushHistory()
            target.color = color
        }
        invalidate()
    }

    // ------------------------------------------------------------------
    // Text editing visibility
    // ------------------------------------------------------------------

    fun startEditingText(op: CanvasOp.Text?) {
        textBeingEdited = op
        invalidate()
    }

    fun stopEditingText() {
        textBeingEdited = null
        invalidate()
    }

    // ------------------------------------------------------------------
    // Geometry / state
    // ------------------------------------------------------------------

    fun imageEdited(): Boolean {
        if (ops.isNotEmpty()) return true
        val a = FloatArray(9)
        val b = FloatArray(9)
        baseMatrix.getValues(a)
        fitMatrix.getValues(b)
        return a.indices.any { abs(a[it] - b[it]) > 0.5f }
    }

    private fun computeRect() {
        val pad = 24f * resources.displayMetrics.density
        val s = max(1f, min(width.toFloat(), height.toFloat()) - 2 * pad)
        rect.set(
            (width - s) / 2f,
            (height - s) / 2f,
            (width + s) / 2f,
            (height + s) / 2f
        )
    }

    private fun recalculateFit(preserveCurrentTransform: Boolean) {
        val preserved = if (preserveCurrentTransform && rect.width() > 0) {
            baseTransform512()
        } else null

        computeRect()
        if (srcW <= 0 || srcH <= 0 || rect.width() <= 0) return

        val sc = min(rect.width() / srcW, rect.height() / srcH)
        fitMatrix.reset()
        fitMatrix.postScale(sc, sc)
        fitMatrix.postTranslate(
            rect.centerX() - srcW * sc / 2f,
            rect.centerY() - srcH * sc / 2f
        )

        baseMatrix.set(fitMatrix)
        if (preserved != null) setBaseTransform512(preserved)
        invalidate()
    }

    private fun recalculateFitKeepingRestoredState() {
        if (pendingRestoreState != null) {
            recalculateFit(preserveCurrentTransform = false)
            applyPendingRestoreState()
        } else {
            recalculateFit(preserveCurrentTransform = restoredStateApplied)
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        recalculateFitKeepingRestoredState()
    }

    internal fun toSticker(x: Float, y: Float): PointF = PointF(
        (x - rect.left) * 512f / rect.width(),
        (y - rect.top) * 512f / rect.height()
    )

    internal fun hitTest(p: PointF): CanvasOp.Text? {
        for (op in ops.asReversed()) {
            if (op is CanvasOp.Text) {
                if (op === textBeingEdited) continue
                textPaint.textSize = op.size
                val w = textPaint.measureText(op.text)
                val dx = p.x - op.x
                val dy = p.y - op.y
                val rad = Math.toRadians(op.rotation.toDouble())
                val c = cos(rad).toFloat()
                val s = sin(rad).toFloat()
                val lx = dx * c + dy * s
                val ly = -dx * s + dy * c
                val hitPad = 8f
                if (lx >= -hitPad && lx <= w + hitPad &&
                    ly >= -op.size && ly <= op.size * 0.35f
                ) {
                    return op
                }
            }
        }
        return null
    }

    // ------------------------------------------------------------------
    // Touch / drawing
    // ------------------------------------------------------------------

    override fun onTouchEvent(event: MotionEvent): Boolean =
        touchHandler.onTouchEvent(event)

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (rect.width() <= 0) computeRect()

        canvas.save()
        canvas.clipRect(rect)
        val bmp = bitmap
        val anim = animDrawable
        when {
            bmp != null -> canvas.drawBitmap(bmp, baseMatrix, null)
            anim != null -> {
                canvas.save()
                canvas.concat(baseMatrix)
                anim.draw(canvas)
                canvas.restore()
            }
            else -> canvas.drawText(
                "512 × 512", rect.centerX(), rect.centerY(), placeholderPaint
            )
        }
        canvas.restore()
        canvas.drawRect(rect, borderPaint)

        val k = rect.width() / 512f
        canvas.save()
        canvas.clipRect(rect)
        canvas.translate(rect.left, rect.top)
        canvas.scale(k, k)
        painter.drawOps(canvas)
        painter.drawSelection(canvas)
        canvas.restore()
    }

    // ------------------------------------------------------------------
    // Configuration/state persistence
    // ------------------------------------------------------------------

    /**
     * Captures the complete editable canvas. Matrices are stored in the
     * orientation-independent 512x512 sticker coordinate system, not in
     * screen pixels, so the same transform can be restored after rotation.
     */
    fun saveCanvasState(includeHistory: Boolean = true): Bundle {
        val result = Bundle()
        val saveOps = ArrayList(ops)
        activeStroke?.let { stroke ->
            if (saveOps.none { it === stroke }) saveOps.add(stroke)
        }

        result.putInt(STATE_VERSION, 1)
        result.putFloatArray(STATE_MATRIX, baseTransform512())
        result.putInt(STATE_COLOR, currentColor)
        result.putString(STATE_MODE, mode.name)
        result.putInt(STATE_SELECTED, saveOps.indexOfFirst { it === selectedText })
        result.putParcelableArrayList(STATE_OPS, encodeOps(saveOps))

        if (includeHistory) {
            val snapshots = ArrayList<Bundle>(history.size)
            history.forEach { snapshot ->
                snapshots.add(Bundle().apply {
                    putFloatArray(STATE_MATRIX, snapshot.matrix512)
                    putParcelableArrayList(STATE_OPS, encodeOps(snapshot.ops))
                })
            }
            result.putParcelableArrayList(STATE_HISTORY, snapshots)
        }
        return result
    }

    /**
     * May be called before the View has been measured. In that case restoration
     * is deferred until the new canvas rectangle is available.
     */
    fun restoreCanvasState(state: Bundle) {
        pendingRestoreState = Bundle(state)
        if (width > 0 && height > 0 && rect.width() > 0f) {
            applyPendingRestoreState()
        }
    }

    private fun applyPendingRestoreState() {
        val state = pendingRestoreState ?: return
        if (rect.width() <= 0f) return

        state.getFloatArray(STATE_MATRIX)?.let(::setBaseTransform512)
        currentColor = state.getInt(STATE_COLOR, Color.WHITE)
        mode = runCatching {
            CanvasMode.valueOf(state.getString(STATE_MODE) ?: CanvasMode.INTERACT.name)
        }.getOrDefault(CanvasMode.INTERACT)

        ops.clear()
        ops.addAll(decodeOps(state.getParcelableArrayList(STATE_OPS)))

        selectedText = state.getInt(STATE_SELECTED, -1)
            .takeIf { it in ops.indices }
            ?.let { ops[it] as? CanvasOp.Text }
        textBeingEdited = null
        activeStroke = null
        touchTarget = null
        isMultiTouch = false
        gestureRecorded = false

        history.clear()
        state.getParcelableArrayList<Bundle>(STATE_HISTORY)?.forEach { item ->
            val matrix = item.getFloatArray(STATE_MATRIX) ?: return@forEach
            val oldOps = decodeOps(item.getParcelableArrayList(STATE_OPS))
            history.add(Snapshot(matrix, oldOps))
        }
        if (history.size > MAX_HISTORY) {
            history.subList(0, history.size - MAX_HISTORY).clear()
        }

        pendingRestoreState = null
        restoredStateApplied = true
        onHistoryChanged?.invoke()
        invalidate()
    }

    private fun setBaseTransform512(values: FloatArray) {
        if (values.size < 6 || rect.width() <= 0f) return
        val k = rect.width() / 512f
        val screen = floatArrayOf(
            values[0] * k,
            values[1] * k,
            rect.left + values[2] * k,
            values[3] * k,
            values[4] * k,
            rect.top + values[5] * k,
            0f, 0f, 1f
        )
        baseMatrix.setValues(screen)
        invalidate()
    }

    private fun encodeOps(source: List<CanvasOp>): ArrayList<Bundle> =
        ArrayList<Bundle>(source.size).apply {
            source.forEach { op ->
                add(Bundle().apply {
                    when (op) {
                        is CanvasOp.Stroke -> {
                            putString(STATE_OP_TYPE, "stroke")
                            putFloatArray(STATE_PATH, pathToPoints(op.path))
                            putInt(STATE_OP_COLOR, op.color)
                            putFloat(STATE_OP_WIDTH, op.width)
                        }
                        is CanvasOp.Text -> {
                            putString(STATE_OP_TYPE, "text")
                            putFloat(STATE_X, op.x)
                            putFloat(STATE_Y, op.y)
                            putString(STATE_TEXT, op.text)
                            putInt(STATE_OP_COLOR, op.color)
                            putFloat(STATE_SIZE, op.size)
                            putFloat(STATE_ROTATION, op.rotation)
                        }
                    }
                })
            }
        }

    private fun decodeOps(encoded: ArrayList<Bundle>?): List<CanvasOp> =
        encoded.orEmpty().mapNotNull { item ->
            when (item.getString(STATE_OP_TYPE)) {
                "stroke" -> {
                    val points = item.getFloatArray(STATE_PATH) ?: return@mapNotNull null
                    if (points.size < 2) return@mapNotNull null
                    val path = Path().apply {
                        moveTo(points[0], points[1])
                        var i = 2
                        while (i + 1 < points.size) {
                            lineTo(points[i], points[i + 1])
                            i += 2
                        }
                    }
                    CanvasOp.Stroke(
                        path,
                        item.getInt(STATE_OP_COLOR, Color.WHITE),
                        item.getFloat(STATE_OP_WIDTH, 12f)
                    )
                }
                "text" -> CanvasOp.Text(
                    item.getFloat(STATE_X),
                    item.getFloat(STATE_Y),
                    item.getString(STATE_TEXT).orEmpty(),
                    item.getInt(STATE_OP_COLOR, Color.WHITE),
                    item.getFloat(STATE_SIZE, 48f),
                    item.getFloat(STATE_ROTATION, 0f)
                )
                else -> null
            }
        }

    /**
     * User-drawn paths are polylines. PathMeasure samples them densely enough
     * to reconstruct the same visible line on every supported API level.
     */
    private fun pathToPoints(path: Path): FloatArray {
        val measure = PathMeasure(path, false)
        val length = measure.length
        if (length <= 0f) {
            val pos = FloatArray(2)
            measure.getPosTan(0f, pos, null)
            return pos
        }
        val steps = ceil(length / 1.25f).toInt().coerceIn(1, 4096)
        val points = FloatArray((steps + 1) * 2)
        val pos = FloatArray(2)
        var out = 0
        for (i in 0..steps) {
            val distance = length * i / steps
            if (measure.getPosTan(distance, pos, null)) {
                points[out++] = pos[0]
                points[out++] = pos[1]
            }
        }
        return if (out == points.size) points else points.copyOf(out)
    }

    // ------------------------------------------------------------------
    // Export
    // ------------------------------------------------------------------

    /** Static export: base + overlays at 512x512. */
    fun export(): Bitmap {
        val out = Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        val bmp = bitmap
        if (bmp != null && rect.width() > 0) {
            val k = 512f / rect.width()
            c.save()
            c.scale(k, k)
            c.translate(-rect.left, -rect.top)
            c.drawBitmap(bmp, baseMatrix, null)
            c.restore()
        }
        painter.drawOps(c)
        return out
    }

    /** Overlay-only 512x512 RGBA (fed to the native animated encoder). */
    fun exportOverlay(): Bitmap {
        val out = Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888)
        painter.drawOps(Canvas(out))
        return out
    }

    fun baseTransform512(): FloatArray {
        if (rect.width() <= 0) return floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f)
        val v = FloatArray(9)
        baseMatrix.getValues(v)
        val k = 512f / rect.width()
        return floatArrayOf(
            v[Matrix.MSCALE_X] * k,
            v[Matrix.MSKEW_X] * k,
            (v[Matrix.MTRANS_X] - rect.left) * k,
            v[Matrix.MSKEW_Y] * k,
            v[Matrix.MSCALE_Y] * k,
            (v[Matrix.MTRANS_Y] - rect.top) * k
        )
    }

    private companion object {
        const val MAX_HISTORY = 60
        const val STATE_VERSION = "canvas_state_version"
        const val STATE_MATRIX = "canvas_matrix_512"
        const val STATE_COLOR = "canvas_color"
        const val STATE_MODE = "canvas_mode"
        const val STATE_SELECTED = "canvas_selected"
        const val STATE_OPS = "canvas_ops"
        const val STATE_HISTORY = "canvas_history"
        const val STATE_OP_TYPE = "type"
        const val STATE_PATH = "path"
        const val STATE_OP_COLOR = "op_color"
        const val STATE_OP_WIDTH = "op_width"
        const val STATE_X = "x"
        const val STATE_Y = "y"
        const val STATE_TEXT = "text"
        const val STATE_SIZE = "size"
        const val STATE_ROTATION = "rotation"
    }
}