package com.tharunbirla.librecuts.customviews

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.ScaleGestureDetector
import android.view.View
import com.tharunbirla.librecuts.models.EditOperation
import com.tharunbirla.librecuts.models.TextPosition
import java.io.File

/**
 * TextOverlayView renders text overlays on top of the video player.
 * This allows users to see text operations in real-time without FFmpeg processing.
 */
class TextOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val paint = Paint().apply {
        color = Color.WHITE
        textSize = 48f
        isAntiAlias = true
        setShadowLayer(4f, 2f, 2f, Color.BLACK)
    }

    private var isDraggingSubtitle = false
    private var isPinchingSubtitle = false
    private var hasMovedSubtitle = false
    private var dragStartX = 0f
    private var dragStartY = 0f
    private var initialRelativeX = 0.5f
    private var initialRelativeY = 0.8f
    private var currentDragRelX = 0.5f
    private var currentDragRelY = 0.8f
    private var initialFontSize = 22
    private var currentPinchFontSize = 22
    private var pinchScaleAccum = 1f
    private var activeRenderedCueIndex: Int? = null
    private var hasVisibleCaptionBounds = false
    private var showSnapCenterX = false
    private var showSnapCenterY = false
    private var lastCaptionTapTimeMs = 0L

    private val subtitleBounds = android.graphics.RectF()
    private val selectionPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FF2A6D") // LibreCuts Electric Pink
        style = Paint.Style.STROKE
        strokeWidth = 3f
        pathEffect = DashPathEffect(floatArrayOf(12f, 8f), 0f)
    }
    private val snapGuidePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#CC00E5FF") // CapCut-style cyan center snap guide
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
        pathEffect = DashPathEffect(floatArrayOf(14f, 8f), 0f)
    }

    var isSubtitlesEditingActive: Boolean = false
        set(value) {
            field = value
            invalidate()
        }
    var isCaptionSelectedOnTimeline: Boolean = false
        set(value) {
            field = value
            invalidate()
        }
    var allowDirectCaptionInteraction: Boolean = true
    var subtitleOperation: EditOperation.AddSubtitles? = null
        set(value) {
            field = value
            this.subtitleCues = value?.cues ?: emptyList()
            rebuildCaptionWindows()
            invalidate()
        }
    var onSubtitlePositionChanged: ((relativeX: Float, relativeY: Float) -> Unit)? = null
    var onSubtitleTransformPreview: ((cueIndex: Int?, relativeX: Float, relativeY: Float, fontSize: Int) -> Unit)? = null
    var onSubtitleTransformCommitted: ((cueIndex: Int?, relativeX: Float, relativeY: Float, fontSize: Int) -> Unit)? = null
    var onSubtitleTapped: ((cueIndex: Int?) -> Unit)? = null
    var onSubtitleDoubleTapped: ((cueIndex: Int?) -> Unit)? = null

    private val scaleGestureDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                val subOp = subtitleOperation ?: return false
                if (!hasVisibleCaptionBounds) return false
                isPinchingSubtitle = true
                hasMovedSubtitle = true
                val cueIdx = activeRenderedCueIndex
                val cueOverrideSize = if (cueIdx != null && cueIdx in subOp.cues.indices) {
                    subOp.cues[cueIdx].fontSizeOverride
                } else null
                initialFontSize = cueOverrideSize ?: subOp.fontSize
                currentPinchFontSize = initialFontSize
                pinchScaleAccum = 1f
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                if (!isPinchingSubtitle) return false
                pinchScaleAccum *= detector.scaleFactor
                val nextSize = (initialFontSize * pinchScaleAccum).toInt().coerceIn(10, 80)
                if (nextSize != currentPinchFontSize) {
                    currentPinchFontSize = nextSize
                    onSubtitleTransformPreview?.invoke(
                        activeRenderedCueIndex,
                        currentDragRelX,
                        currentDragRelY,
                        currentPinchFontSize
                    )
                }
                return true
            }

            override fun onScaleEnd(detector: ScaleGestureDetector) {
                isPinchingSubtitle = false
            }
        }
    )

    private var overlayOperations: List<EditOperation> = emptyList()
    private val bitmapCache = mutableMapOf<String, Bitmap>()

    private fun loadBitmapFromUri(uri: android.net.Uri): Bitmap? {
        val cacheKey = uri.toString()
        if (bitmapCache.containsKey(cacheKey)) {
            return bitmapCache[cacheKey]
        }
        try {
            val bitmap = if (uri.scheme == "content") {
                context.contentResolver.openInputStream(uri)?.use { inputStream ->
                    BitmapFactory.decodeStream(inputStream)
                }
            } else {
                val path = uri.path
                if (path != null && File(path).exists()) {
                    BitmapFactory.decodeFile(path)
                } else {
                    null
                }
            }
            if (bitmap != null) {
                bitmapCache[cacheKey] = bitmap
                return bitmap
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return null
    }

    private var videoWidth = 0
    private var videoHeight = 0
    var currentPositionMs: Long = 0L
        set(value) {
            field = value
            invalidate()
        }
    var hiddenOperationId: String? = null
        set(value) {
            field = value
            invalidate()
        }

    private var subtitleCues: List<com.tharunbirla.librecuts.models.SubtitleCue> = emptyList()
    private var cachedCaptionWindows: List<com.tharunbirla.librecuts.captions.CaptionDisplayWindow> = emptyList()

    private fun rebuildCaptionWindows() {
        val style = subtitleOperation?.resolvedCaptionStyle()
            ?: com.tharunbirla.librecuts.models.CaptionStyleConfig()
        cachedCaptionWindows = com.tharunbirla.librecuts.captions.CaptionWordTimingEngine.buildDisplayWindows(
            cues = subtitleCues,
            displayMode = style.displayMode
        )
    }

    fun setTextOperations(operations: List<EditOperation.AddText>) {
        this.overlayOperations = operations
        invalidate()
    }

    fun setOverlayOperations(operations: List<EditOperation>) {
        this.overlayOperations = operations
        invalidate()
    }

    fun setSubtitleCues(cues: List<com.tharunbirla.librecuts.models.SubtitleCue>) {
        this.subtitleCues = cues
        rebuildCaptionWindows()
        invalidate()
    }

    fun setVideoSize(width: Int, height: Int) {
        this.videoWidth = width
        this.videoHeight = height
        invalidate()
    }

    private fun getVideoRect(): android.graphics.RectF {
        val rect = android.graphics.RectF()
        if (width <= 0 || height <= 0 || videoWidth <= 0 || videoHeight <= 0) {
            rect.set(0f, 0f, width.toFloat(), height.toFloat())
            return rect
        }

        val containerRatio = width.toFloat() / height
        val videoRatio = videoWidth.toFloat() / videoHeight

        if (videoRatio > containerRatio) {
            val h = width / videoRatio
            val top = (height - h) / 2f
            rect.set(0f, top, width.toFloat(), top + h)
        } else {
            val w = height * videoRatio
            val left = (width - w) / 2f
            rect.set(left, 0f, left + w, height.toFloat())
        }
        return rect
    }

    private fun interpolateKeyframes(
        keyframes: List<EditOperation.KeyframePoint>,
        timeMs: Long,
        defaultValue: Float
    ): Float {
        if (keyframes.isEmpty()) return defaultValue
        val sorted = keyframes.sortedBy { it.timeMs }
        if (timeMs <= sorted.first().timeMs) {
            return sorted.first().valueX
        }
        if (timeMs >= sorted.last().timeMs) {
            return sorted.last().valueX
        }
        for (i in 0 until sorted.size - 1) {
            val k1 = sorted[i]
            val k2 = sorted[i + 1]
            if (timeMs >= k1.timeMs && timeMs <= k2.timeMs) {
                val progress = (timeMs - k1.timeMs).toFloat() / (k2.timeMs - k1.timeMs)
                return k1.valueX + progress * (k2.valueX - k1.valueX)
            }
        }
        return defaultValue
    }

    private fun interpolateKeyframePosition(
        keyframes: List<EditOperation.KeyframePoint>,
        timeMs: Long,
        defaultX: Float,
        defaultY: Float
    ): Pair<Float, Float> {
        if (keyframes.isEmpty()) return Pair(defaultX, defaultY)
        val sorted = keyframes.sortedBy { it.timeMs }
        if (timeMs <= sorted.first().timeMs) {
            return Pair(sorted.first().valueX, sorted.first().valueY)
        }
        if (timeMs >= sorted.last().timeMs) {
            return Pair(sorted.last().valueX, sorted.last().valueY)
        }
        for (i in 0 until sorted.size - 1) {
            val k1 = sorted[i]
            val k2 = sorted[i + 1]
            if (timeMs >= k1.timeMs && timeMs <= k2.timeMs) {
                val progress = (timeMs - k1.timeMs).toFloat() / (k2.timeMs - k1.timeMs)
                val x = k1.valueX + progress * (k2.valueX - k1.valueX)
                val y = k1.valueY + progress * (k2.valueY - k1.valueY)
                return Pair(x, y)
            }
        }
        return Pair(defaultX, defaultY)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        val videoRect = getVideoRect()
        val scale = if (videoHeight > 0) videoRect.height() / videoHeight.toFloat() else 1f

        for (op in overlayOperations) {
            if (op is EditOperation.AddText) {
                if (op.id == hiddenOperationId) continue
                val start = op.startTimeMs ?: 0L
                val end = op.endTimeMs ?: Long.MAX_VALUE
                if (currentPositionMs < start || currentPositionMs > end) continue

                paint.textSize = op.fontSize * scale
                if (op.fontPath != null) {
                    try {
                        paint.typeface = android.graphics.Typeface.createFromFile(op.fontPath)
                    } catch (e: Exception) {
                        paint.typeface = android.graphics.Typeface.DEFAULT
                    }
                } else {
                    paint.typeface = android.graphics.Typeface.DEFAULT
                }

                val relativeTimeMs = currentPositionMs - start
                val interpolatedPos = if (op.positionKeyframes.isNotEmpty()) {
                    interpolateKeyframePosition(op.positionKeyframes, relativeTimeMs, op.relativeX ?: 0.5f, op.relativeY ?: 0.5f)
                } else {
                    Pair(op.relativeX, op.relativeY)
                }
                val interpolatedOpacity = if (op.opacityKeyframes.isNotEmpty()) {
                    interpolateKeyframes(op.opacityKeyframes, relativeTimeMs, op.opacity)
                } else {
                    op.opacity
                }

                val baseColorInt = try { Color.parseColor(op.color) } catch (e: Exception) { Color.WHITE }
                val alphaInt = (interpolatedOpacity * 255).toInt().coerceIn(0, 255)
                paint.color = Color.argb(alphaInt, Color.red(baseColorInt), Color.green(baseColorInt), Color.blue(baseColorInt))
                
                paint.letterSpacing = op.letterSpacing

                val lines = op.text.split("\n")
                val textHeight = (paint.descent() - paint.ascent()) + op.lineSpacing * scale
                val totalHeight = lines.size * textHeight
                
                // Find max width among lines
                var maxTextWidth = 0f
                for (line in lines) {
                    val w = paint.measureText(line)
                    if (w > maxTextWidth) maxTextWidth = w
                }

                val startX: Float
                val startY: Float

                val rx = interpolatedPos.first
                val ry = interpolatedPos.second
                val hasCustomPos = rx != null && ry != null || op.positionKeyframes.isNotEmpty()

                if (hasCustomPos) {
                    // WYSIWYG drag-and-drop coordinates (fractional 0.0–1.0) relative to text center
                    val cx = rx ?: 0.5f
                    val cy = ry ?: 0.5f
                    val centerX = videoRect.left + (cx * videoRect.width())
                    val centerY = videoRect.top + (cy * videoRect.height())
                    startX = centerX - (maxTextWidth / 2f)
                    startY = centerY - (totalHeight / 2f) + (textHeight / 2f) - ((paint.ascent() + paint.descent()) / 2f)
                } else {
                    val rectW = videoRect.width()
                    val rectH = videoRect.height()
                    val rectL = videoRect.left
                    val rectT = videoRect.top

                    when (op.position) {
                        TextPosition.TOP_LEFT -> {
                            startX = rectL + 16f
                            startY = rectT + 32f - paint.ascent()
                        }
                        TextPosition.TOP_CENTER -> {
                            startX = rectL + (rectW - maxTextWidth) / 2
                            startY = rectT + 32f - paint.ascent()
                        }
                        TextPosition.TOP_RIGHT -> {
                            startX = rectL + rectW - maxTextWidth - 16f
                            startY = rectT + 32f - paint.ascent()
                        }
                        TextPosition.CENTER_LEFT -> {
                            startX = rectL + 16f
                            startY = rectT + rectH / 2 - totalHeight / 2 - paint.ascent()
                        }
                        TextPosition.CENTER -> {
                            startX = rectL + (rectW - maxTextWidth) / 2
                            startY = rectT + rectH / 2 - totalHeight / 2 - paint.ascent()
                        }
                        TextPosition.CENTER_RIGHT -> {
                            startX = rectL + rectW - maxTextWidth - 16f
                            startY = rectT + rectH / 2 - totalHeight / 2 - paint.ascent()
                        }
                        TextPosition.BOTTOM_LEFT -> {
                            startX = rectL + 16f
                            startY = rectT + rectH - 16f - totalHeight + textHeight - paint.descent()
                        }
                        TextPosition.BOTTOM_CENTER -> {
                            startX = rectL + (rectW - maxTextWidth) / 2
                            startY = rectT + rectH - 16f - totalHeight + textHeight - paint.descent()
                        }
                        TextPosition.BOTTOM_RIGHT -> {
                            startX = rectL + rectW - maxTextWidth - 16f
                            startY = rectT + rectH - 16f - totalHeight + textHeight - paint.descent()
                        }
                        TextPosition.CENTER_BOTTOM -> {
                            startX = rectL + (rectW - maxTextWidth) / 2
                            startY = rectT + rectH - 16f - totalHeight + textHeight - paint.descent()
                        }
                        TextPosition.CENTER_TOP -> {
                            startX = rectL + (rectW - maxTextWidth) / 2
                            startY = rectT + 32f - paint.ascent()
                        }
                    }
                }

                // Draw each line
                for ((index, line) in lines.withIndex()) {
                    val lineW = paint.measureText(line)
                    val lineX = when (op.textAlign) {
                        "left", "L" -> startX
                        "right", "R" -> startX + maxTextWidth - lineW
                        else -> startX + (maxTextWidth - lineW) / 2 // center
                    }
                    val lineY = startY + (index * textHeight)

                    if (op.borderThickness > 0) {
                        paint.style = Paint.Style.STROKE
                        paint.strokeWidth = op.borderThickness * scale
                        paint.strokeJoin = Paint.Join.ROUND
                        val borderColorInt = try { Color.parseColor(op.borderColor) } catch (e: Exception) { Color.BLACK }
                        paint.color = Color.argb(alphaInt, Color.red(borderColorInt), Color.green(borderColorInt), Color.blue(borderColorInt))
                        canvas.drawText(line, lineX, lineY, paint)

                        paint.style = Paint.Style.FILL
                        paint.color = Color.argb(alphaInt, Color.red(baseColorInt), Color.green(baseColorInt), Color.blue(baseColorInt))
                    } else {
                        paint.style = Paint.Style.FILL
                    }
                    
                    canvas.drawText(line, lineX, lineY, paint)
                }
            }
        }

        // Render CapCut-style animated / templated captions using shared WYSIWYG renderer
        hasVisibleCaptionBounds = false
        activeRenderedCueIndex = null
        val subOp = subtitleOperation
        if (subOp != null) {
            val style = subOp.resolvedCaptionStyle()
            val effectiveTimeMs = (currentPositionMs + style.syncOffsetMs).coerceAtLeast(0L)
            val activeState = com.tharunbirla.librecuts.captions.CaptionWordTimingEngine
                .resolveActiveStateFromWindows(cachedCaptionWindows, effectiveTimeMs)
                ?: if (isSubtitlesEditingActive) {
                    val previewText = when (style.displayMode) {
                        com.tharunbirla.librecuts.models.CaptionDisplayMode.WORD_BY_WORD -> "CAPTIONS"
                        com.tharunbirla.librecuts.models.CaptionDisplayMode.THREE_WORDS -> "Watch captions pop"
                        com.tharunbirla.librecuts.models.CaptionDisplayMode.FULL_SENTENCE -> "Watch your captions come alive"
                    }
                    val previewCue = com.tharunbirla.librecuts.models.SubtitleCue(0L, 2000L, previewText)
                    val previewWords = com.tharunbirla.librecuts.captions.CaptionWordTimingEngine.resolveWordsForCue(previewCue)
                    val activeIdx = (previewWords.size / 2).coerceIn(0, (previewWords.size - 1).coerceAtLeast(0))
                    com.tharunbirla.librecuts.captions.ActiveCaptionState(
                        window = com.tharunbirla.librecuts.captions.CaptionDisplayWindow(0L, 2000L, previewWords),
                        activeWordIndex = activeIdx,
                        activeWordProgress = 0.35f
                    )
                } else {
                    null
                }

            if (activeState != null) {
                hasVisibleCaptionBounds = true
                activeRenderedCueIndex = activeState.window.cueIndex.takeIf { it >= 0 }

                // Draw CapCut magnetic center-snap guide lines while dragging
                if (isDraggingSubtitle && showSnapCenterX) {
                    val cx = videoRect.left + videoRect.width() * 0.5f
                    canvas.drawLine(cx, videoRect.top, cx, videoRect.bottom, snapGuidePaint)
                }
                if (isDraggingSubtitle && showSnapCenterY) {
                    val cy = videoRect.top + videoRect.height() * 0.5f
                    canvas.drawLine(videoRect.left, cy, videoRect.right, cy, snapGuidePaint)
                }

                com.tharunbirla.librecuts.captions.CaptionTemplateRenderer.drawCaption(
                    canvas = canvas,
                    videoRect = videoRect,
                    state = activeState,
                    subOp = subOp,
                    style = style,
                    outBounds = subtitleBounds
                )

                // Draw dotted selection border when editing captions or selected on timeline
                if (isSubtitlesEditingActive || isCaptionSelectedOnTimeline || isDraggingSubtitle) {
                    canvas.drawRoundRect(subtitleBounds, 10f, 10f, selectionPaint)
                }
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: android.view.MotionEvent): Boolean {
        val subOp = subtitleOperation ?: return false
        if (!allowDirectCaptionInteraction && !isSubtitlesEditingActive) return false
        if (!hasVisibleCaptionBounds) return false

        val videoRect = getVideoRect()
        if (videoRect.width() <= 1f || videoRect.height() <= 1f) return false

        val density = context.resources.displayMetrics.density
        val hitSlop = 18f * density
        val dragSlop = 6f * density

        if (isDraggingSubtitle || event.pointerCount >= 2) {
            scaleGestureDetector.onTouchEvent(event)
        }

        when (event.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> {
                val touchX = event.x
                val touchY = event.y
                val expanded = RectF(
                    subtitleBounds.left - hitSlop,
                    subtitleBounds.top - hitSlop,
                    subtitleBounds.right + hitSlop,
                    subtitleBounds.bottom + hitSlop
                )
                if (expanded.contains(touchX, touchY)) {
                    isDraggingSubtitle = true
                    hasMovedSubtitle = false
                    showSnapCenterX = false
                    showSnapCenterY = false
                    dragStartX = touchX
                    dragStartY = touchY
                    // Anchor directly to actual rendered center so dragging NEVER jumps on first touch
                    initialRelativeX = ((subtitleBounds.centerX() - videoRect.left) / videoRect.width()).coerceIn(0.05f, 0.95f)
                    initialRelativeY = ((subtitleBounds.centerY() - videoRect.top) / videoRect.height()).coerceIn(0.05f, 0.95f)
                    currentDragRelX = initialRelativeX
                    currentDragRelY = initialRelativeY
                    val cueIdx = activeRenderedCueIndex
                    initialFontSize = if (cueIdx != null && cueIdx in subOp.cues.indices) {
                        subOp.cues[cueIdx].fontSizeOverride ?: subOp.fontSize
                    } else subOp.fontSize
                    currentPinchFontSize = initialFontSize
                    parent?.requestDisallowInterceptTouchEvent(true)
                    invalidate()
                    return true
                }
                return false
            }

            android.view.MotionEvent.ACTION_MOVE -> {
                if (!isDraggingSubtitle) return false
                if (isPinchingSubtitle || event.pointerCount >= 2) return true

                val deltaX = event.x - dragStartX
                val deltaY = event.y - dragStartY
                if (!hasMovedSubtitle && kotlin.math.hypot(deltaX.toDouble(), deltaY.toDouble()) < dragSlop) {
                    return true
                }
                hasMovedSubtitle = true

                var newRelX = (initialRelativeX + deltaX / videoRect.width()).coerceIn(0.05f, 0.95f)
                var newRelY = (initialRelativeY + deltaY / videoRect.height()).coerceIn(0.05f, 0.95f)

                // Magnetic center snap (within +-2.5% of video center)
                showSnapCenterX = kotlin.math.abs(newRelX - 0.5f) < 0.025f
                showSnapCenterY = kotlin.math.abs(newRelY - 0.5f) < 0.025f
                if (showSnapCenterX) newRelX = 0.5f
                if (showSnapCenterY) newRelY = 0.5f

                currentDragRelX = newRelX
                currentDragRelY = newRelY

                val previewCb = onSubtitleTransformPreview
                if (previewCb != null) {
                    previewCb.invoke(activeRenderedCueIndex, newRelX, newRelY, currentPinchFontSize)
                } else {
                    onSubtitlePositionChanged?.invoke(newRelX, newRelY)
                }
                invalidate()
                return true
            }

            android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                if (!isDraggingSubtitle) return false
                val moved = hasMovedSubtitle
                val cueIdx = activeRenderedCueIndex
                isDraggingSubtitle = false
                isPinchingSubtitle = false
                hasMovedSubtitle = false
                showSnapCenterX = false
                showSnapCenterY = false
                parent?.requestDisallowInterceptTouchEvent(false)
                invalidate()

                if (moved) {
                    val commitCb = onSubtitleTransformCommitted
                    if (commitCb != null) {
                        commitCb.invoke(cueIdx, currentDragRelX, currentDragRelY, currentPinchFontSize)
                    } else {
                        onSubtitlePositionChanged?.invoke(currentDragRelX, currentDragRelY)
                    }
                } else if (event.actionMasked == android.view.MotionEvent.ACTION_UP) {
                    val now = android.os.SystemClock.uptimeMillis()
                    if (now - lastCaptionTapTimeMs <= 300L) {
                        lastCaptionTapTimeMs = 0L
                        onSubtitleDoubleTapped?.invoke(cueIdx)
                    } else {
                        lastCaptionTapTimeMs = now
                        onSubtitleTapped?.invoke(cueIdx)
                    }
                }
                return true
            }
        }
        return false
    }

    private fun wrapTextForCanvas(text: String, paint: Paint, maxWidth: Float): List<String> {
        if (maxWidth <= 0f) return listOf(text)
        val resultLines = mutableListOf<String>()
        val rawLines = text.split("\n")
        for (rawLine in rawLines) {
            if (paint.measureText(rawLine) <= maxWidth) {
                resultLines.add(rawLine)
            } else {
                val words = rawLine.split(Regex("\\s+"))
                var currentLine = StringBuilder()
                for (word in words) {
                    if (currentLine.isEmpty()) {
                        currentLine.append(word)
                    } else {
                        val testLine = "$currentLine $word"
                        if (paint.measureText(testLine) <= maxWidth) {
                            currentLine.append(" ").append(word)
                        } else {
                            resultLines.add(currentLine.toString())
                            currentLine = StringBuilder(word)
                        }
                    }
                }
                if (currentLine.isNotEmpty()) {
                    resultLines.add(currentLine.toString())
                }
            }
        }
        return if (resultLines.isEmpty()) listOf(text) else resultLines
    }
}
