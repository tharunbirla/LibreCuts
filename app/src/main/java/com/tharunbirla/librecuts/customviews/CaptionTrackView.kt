package com.tharunbirla.librecuts.customviews

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.text.TextPaint
import android.text.TextUtils
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import com.tharunbirla.librecuts.models.SubtitleCue
import com.tharunbirla.librecuts.utils.performAppHapticFeedback
import kotlin.math.abs

/**
 * CapCut-style single-row interactive Caption Track lane rendered directly on the main timeline.
 * Displays every [SubtitleCue] as an individual selectable, draggable, and trimmable block
 * aligned 1:1 with the timeline's `customMsPerPixel` scale.
 */
class CaptionTrackView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    enum class DragMode { NONE, TRIM_LEFT, TRIM_RIGHT, SHIFT_BODY }

    var totalDurationMs: Long = 0L
        set(value) {
            field = value.coerceAtLeast(0L)
            invalidate()
        }

    var customMsPerPixel: Float? = null
        set(value) {
            field = value
            invalidate()
        }

    var cues: List<SubtitleCue> = emptyList()
        set(value) {
            field = value
            if (selectedCueIndex != null && selectedCueIndex!! !in value.indices) {
                selectedCueIndex = null
            }
            invalidate()
        }

    var selectedCueIndex: Int? = null
        set(value) {
            field = value
            invalidate()
        }

    var onCueSelected: ((cueIndex: Int?) -> Unit)? = null
    var onDragStateChanged: ((isDragging: Boolean) -> Unit)? = null
    var onCueTimingPreview: ((cueIndex: Int, newStartMs: Long, newEndMs: Long, isShift: Boolean) -> Unit)? = null
    var onCueTimingCommitted: ((cueIndex: Int, newStartMs: Long, newEndMs: Long, isShift: Boolean) -> Unit)? = null

    private val density = context.resources.displayMetrics.density
    private val cornerRadius = 7f * density
    private val blockGap = 1.5f * density
    private val handleVisualWidth = 10f * density
    private val handleTouchWidth = 22f * density
    private val touchSlop = 6f * density

    private val blockPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#CC009688") // CapCut-inspired teal caption lane
    }
    private val selectedBlockPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#E600B8A9")
    }
    private val selectionBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.2f * density
        color = Color.parseColor("#FF2A6D") // LibreCuts Electric Pink
    }
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }
    private val gripPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#FF2A6D")
    }
    private val overrideDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#FFD60A")
    }
    private val labelPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 11.5f * density
        isFakeBoldText = true
    }

    private val rect = RectF()
    private val handleRect = RectF()

    // Active drag state
    private var dragMode = DragMode.NONE
    private var draggingIndex = -1
    private var downX = 0f
    private var initialStartMs = 0L
    private var initialEndMs = 0L
    private var previewStartMs = 0L
    private var previewEndMs = 0L
    private var hasExceededSlop = false

    private fun msPerPixel(): Float {
        val custom = customMsPerPixel
        if (custom != null && custom > 0f) return custom
        return if (width > 0 && totalDurationMs > 0L) totalDurationMs.toFloat() / width.toFloat() else 10f
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (totalDurationMs <= 0L || width <= 0 || height <= 0 || cues.isEmpty()) return

        val mpp = msPerPixel()
        val topY = 3f * density
        val bottomY = height.toFloat() - 3f * density
        val textBaselineY = (topY + bottomY) / 2f - (labelPaint.ascent() + labelPaint.descent()) / 2f

        for (i in cues.indices) {
            val cue = cues[i]
            val startMs = if (dragMode != DragMode.NONE && i == draggingIndex) previewStartMs else cue.startTimeMs
            val endMs = if (dragMode != DragMode.NONE && i == draggingIndex) previewEndMs else cue.endTimeMs
            val left = (startMs / mpp) + blockGap * 0.5f
            val right = ((endMs / mpp) - blockGap * 0.5f).coerceAtLeast(left + 6f * density)

            val isSelected = i == selectedCueIndex
            rect.set(left, topY, right, bottomY)

            canvas.drawRoundRect(rect, cornerRadius, cornerRadius, if (isSelected) selectedBlockPaint else blockPaint)

            // Draw caption text inside block (ellipsized cleanly)
            val padLeft = if (isSelected) handleVisualWidth + 6f * density else 6f * density
            val padRight = if (isSelected) handleVisualWidth + 6f * density else 6f * density
            val availW = (right - left) - padLeft - padRight
            if (availW > 12f * density) {
                val ellipsized = TextUtils.ellipsize(cue.text.trim(), labelPaint, availW, TextUtils.TruncateAt.END)
                canvas.save()
                canvas.clipRect(left + padLeft, topY, right - padRight, bottomY)
                canvas.drawText(ellipsized, 0, ellipsized.length, left + padLeft, textBaselineY, labelPaint)
                canvas.restore()
            }

            // Tiny gold badge dot if this chunk has a custom per-chunk style/position override
            val hasOverride = cue.relativeX != null || cue.relativeY != null ||
                cue.fontSizeOverride != null || cue.styleOverride != null
            if (hasOverride && (right - left) > 16f * density) {
                canvas.drawCircle(right - 6f * density, topY + 6f * density, 2.5f * density, overrideDotPaint)
            }

            if (isSelected) {
                val inset = selectionBorderPaint.strokeWidth / 2f
                rect.set(left + inset, topY + inset, right - inset, bottomY - inset)
                canvas.drawRoundRect(rect, cornerRadius, cornerRadius, selectionBorderPaint)

                // Left trim handle pill
                handleRect.set(left, topY, left + handleVisualWidth, bottomY)
                canvas.drawRoundRect(handleRect, cornerRadius, cornerRadius, handlePaint)
                val gripH = (bottomY - topY) * 0.38f
                val midY = (topY + bottomY) / 2f
                canvas.drawRoundRect(
                    left + handleVisualWidth * 0.35f,
                    midY - gripH / 2f,
                    left + handleVisualWidth * 0.65f,
                    midY + gripH / 2f,
                    2f * density, 2f * density, gripPaint
                )

                // Right trim handle pill
                handleRect.set(right - handleVisualWidth, topY, right, bottomY)
                canvas.drawRoundRect(handleRect, cornerRadius, cornerRadius, handlePaint)
                canvas.drawRoundRect(
                    right - handleVisualWidth * 0.65f,
                    midY - gripH / 2f,
                    right - handleVisualWidth * 0.35f,
                    midY + gripH / 2f,
                    2f * density, 2f * density, gripPaint
                )
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (totalDurationMs <= 0L || cues.isEmpty()) return false
        val mpp = msPerPixel()
        val x = event.x

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = x
                hasExceededSlop = false
                dragMode = DragMode.NONE
                draggingIndex = -1

                // 1. Check trim handles on currently selected chunk first
                val sel = selectedCueIndex
                if (sel != null && sel in cues.indices) {
                    val cue = cues[sel]
                    val left = cue.startTimeMs / mpp
                    val right = cue.endTimeMs / mpp
                    val hitLeft = x in (left - handleTouchWidth * 0.4f)..(left + handleTouchWidth)
                    val hitRight = x in (right - handleTouchWidth)..(right + handleTouchWidth * 0.4f)
                    if (hitLeft || hitRight) {
                        dragMode = if (hitLeft) DragMode.TRIM_LEFT else DragMode.TRIM_RIGHT
                        draggingIndex = sel
                        initialStartMs = cue.startTimeMs
                        initialEndMs = cue.endTimeMs
                        previewStartMs = initialStartMs
                        previewEndMs = initialEndMs
                        parent?.requestDisallowInterceptTouchEvent(true)
                        onDragStateChanged?.invoke(true)
                        performAppHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
                        return true
                    }
                    if (x in left..right) {
                        dragMode = DragMode.SHIFT_BODY
                        draggingIndex = sel
                        initialStartMs = cue.startTimeMs
                        initialEndMs = cue.endTimeMs
                        previewStartMs = initialStartMs
                        previewEndMs = initialEndMs
                        return true
                    }
                }

                // 2. Hit-test any caption block for tap-to-select
                val hitIndex = findCueIndexAtX(x, mpp)
                if (hitIndex != null) {
                    draggingIndex = hitIndex
                    return true
                }

                // 3. Tapped empty area of caption lane -> deselect if selected
                if (sel != null) {
                    selectedCueIndex = null
                    onCueSelected?.invoke(null)
                    return true
                }
                return false
            }

            MotionEvent.ACTION_MOVE -> {
                if (dragMode == DragMode.NONE || draggingIndex !in cues.indices) return false
                val dx = x - downX
                if (!hasExceededSlop && abs(dx) < touchSlop) {
                    return true
                }
                if (!hasExceededSlop) {
                    hasExceededSlop = true
                    parent?.requestDisallowInterceptTouchEvent(true)
                    onDragStateChanged?.invoke(true)
                }

                val deltaMs = (dx * mpp).toLong()
                val minAllowed = if (draggingIndex > 0) cues[draggingIndex - 1].endTimeMs else 0L
                val maxAllowed = if (draggingIndex < cues.lastIndex) cues[draggingIndex + 1].startTimeMs else totalDurationMs
                val minDur = 140L

                when (dragMode) {
                    DragMode.TRIM_LEFT -> {
                        previewStartMs = (initialStartMs + deltaMs).coerceIn(minAllowed, (initialEndMs - minDur).coerceAtLeast(minAllowed))
                        previewEndMs = initialEndMs
                    }
                    DragMode.TRIM_RIGHT -> {
                        previewStartMs = initialStartMs
                        previewEndMs = (initialEndMs + deltaMs).coerceIn((initialStartMs + minDur).coerceAtMost(maxAllowed), maxAllowed)
                    }
                    DragMode.SHIFT_BODY -> {
                        val dur = (initialEndMs - initialStartMs).coerceAtLeast(minDur)
                        val maxStart = (maxAllowed - dur).coerceAtLeast(minAllowed)
                        val nextStart = (initialStartMs + deltaMs).coerceIn(minAllowed, maxStart)
                        previewStartMs = nextStart
                        previewEndMs = (nextStart + dur).coerceAtMost(maxAllowed)
                    }
                    DragMode.NONE -> Unit
                }

                invalidate()
                onCueTimingPreview?.invoke(draggingIndex, previewStartMs, previewEndMs, dragMode == DragMode.SHIFT_BODY)
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val activeDrag = dragMode
                val idx = draggingIndex
                val didDrag = hasExceededSlop

                dragMode = DragMode.NONE
                draggingIndex = -1
                hasExceededSlop = false
                parent?.requestDisallowInterceptTouchEvent(false)

                if (activeDrag != DragMode.NONE && didDrag && idx in cues.indices) {
                    onDragStateChanged?.invoke(false)
                    if (previewStartMs != initialStartMs || previewEndMs != initialEndMs) {
                        onCueTimingCommitted?.invoke(idx, previewStartMs, previewEndMs, activeDrag == DragMode.SHIFT_BODY)
                    }
                    return true
                }

                if (activeDrag == DragMode.TRIM_LEFT || activeDrag == DragMode.TRIM_RIGHT) {
                    onDragStateChanged?.invoke(false)
                    return true
                }

                // Pure tap -> select chunk (or keep selected if already selected)
                if (event.actionMasked == MotionEvent.ACTION_UP && idx in cues.indices) {
                    selectedCueIndex = idx
                    performAppHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
                    onCueSelected?.invoke(idx)
                    return true
                }
                return false
            }
        }
        return false
    }

    private fun findCueIndexAtX(x: Float, mpp: Float): Int? {
        for (i in cues.indices) {
            val left = cues[i].startTimeMs / mpp
            val right = (cues[i].endTimeMs / mpp).coerceAtLeast(left + 12f * density)
            if (x in left..right) return i
        }
        return null
    }
}
