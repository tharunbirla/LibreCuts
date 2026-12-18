package com.tharunbirla.librecuts.captions

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import com.tharunbirla.librecuts.models.CaptionHighlightStyle
import com.tharunbirla.librecuts.models.CaptionStyleConfig
import com.tharunbirla.librecuts.models.CaptionWordAnimation
import com.tharunbirla.librecuts.models.EditOperation
import com.tharunbirla.librecuts.models.TextPosition
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.min
import kotlin.math.sin

/**
 * Single-source-of-truth WYSIWYG caption renderer used by BOTH:
 * 1. Real-time ExoPlayer preview (`TextOverlayView`)
 * 2. Pixel-accurate FFmpeg transparent-PNG `concat` export (`VideoEditingViewModel`)
 */
object CaptionTemplateRenderer {

    private data class MeasuredWord(
        val index: Int,
        val text: String,
        val width: Float,
        val isActive: Boolean
    )

    private data class MeasuredLine(
        val words: List<MeasuredWord>,
        val totalWidth: Float
    )

    fun parseColorSafe(hex: String?, fallback: Int): Int {
        if (hex.isNullOrBlank() || hex.equals("none", ignoreCase = true)) return Color.TRANSPARENT
        return try {
            Color.parseColor(hex.trim())
        } catch (_: Exception) {
            fallback
        }
    }

    fun applyAlpha(colorInt: Int, opacity: Float): Int {
        val baseAlpha = Color.alpha(colorInt)
        val finalAlpha = (baseAlpha * opacity.coerceIn(0f, 1f)).toInt().coerceIn(0, 255)
        return Color.argb(finalAlpha, Color.red(colorInt), Color.green(colorInt), Color.blue(colorInt))
    }

    private val typefaceCache = ConcurrentHashMap<String, Typeface>()
    private val baseFileTypefaceCache = ConcurrentHashMap<String, Typeface>()

    // Thread-local pooled Paints so onDraw() does zero per-frame allocations and export stays thread-safe
    private val paintPool = ThreadLocal.withInitial {
        Triple(
            Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG or Paint.LINEAR_TEXT_FLAG).apply {
                style = Paint.Style.FILL
            },
            Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG or Paint.LINEAR_TEXT_FLAG).apply {
                style = Paint.Style.STROKE
                strokeJoin = Paint.Join.ROUND
                strokeCap = Paint.Cap.ROUND
            },
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
            }
        )
    }

    fun resolveTypeface(fontPath: String?, isBold: Boolean, isItalic: Boolean): Typeface {
        val styleInt = when {
            isBold && isItalic -> Typeface.BOLD_ITALIC
            isBold -> Typeface.BOLD
            isItalic -> Typeface.ITALIC
            else -> Typeface.NORMAL
        }
        val key = "${fontPath.orEmpty()}|$styleInt"
        typefaceCache[key]?.let { return it }

        val base = if (!fontPath.isNullOrBlank()) {
            baseFileTypefaceCache.getOrPut(fontPath) {
                try {
                    val f = File(fontPath)
                    if (f.exists()) Typeface.createFromFile(f) else Typeface.DEFAULT
                } catch (_: Exception) {
                    Typeface.DEFAULT
                }
            }
        } else {
            Typeface.DEFAULT
        }
        val styled = Typeface.create(base, styleInt)
        typefaceCache[key] = styled
        return styled
    }

    /**
     * Draws [state] styled by [style] inside [videoRect] on [canvas], and populates [outBounds]
     * with the rendered caption bounding box (for touch hit-testing & selection border).
     */
    fun drawCaption(
        canvas: Canvas,
        videoRect: RectF,
        state: ActiveCaptionState,
        subOp: EditOperation.AddSubtitles,
        style: CaptionStyleConfig = subOp.resolvedCaptionStyle(),
        outBounds: RectF? = null
    ) {
        val words = state.window.words
        if (words.isEmpty() || videoRect.width() <= 1f || videoRect.height() <= 1f) return

        // Resolve per-chunk overrides when Apply-to-All was toggled OFF for this cue
        val effectiveStyle = state.window.cueStyleOverride ?: style
        val effectiveFontSize = state.window.cueFontSizeOverride ?: subOp.fontSize
        val effectiveRelX = state.window.cueRelativeX ?: subOp.relativeX
        val effectiveRelY = state.window.cueRelativeY ?: subOp.relativeY

        // Device-independent scale tied to video canvas height so preview & FFmpeg export match 1:1
        val refScale = (videoRect.height() / 390f).coerceAtLeast(0.25f)
        val textSizePx = effectiveFontSize.coerceIn(10, 96).toFloat() * refScale
        val typeface = resolveTypeface(subOp.fontPath, effectiveStyle.isBold, effectiveStyle.isItalic)

        val (fillPaint, strokePaint, bgPaint) = paintPool.get()!!
        fillPaint.reset()
        fillPaint.flags = Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG or Paint.LINEAR_TEXT_FLAG
        fillPaint.textSize = textSizePx
        fillPaint.typeface = typeface
        fillPaint.letterSpacing = effectiveStyle.letterSpacing.coerceIn(0f, 0.3f)
        fillPaint.style = Paint.Style.FILL

        strokePaint.reset()
        strokePaint.flags = Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG or Paint.LINEAR_TEXT_FLAG
        strokePaint.textSize = textSizePx
        strokePaint.typeface = typeface
        strokePaint.letterSpacing = effectiveStyle.letterSpacing.coerceIn(0f, 0.3f)
        strokePaint.style = Paint.Style.STROKE
        strokePaint.strokeJoin = Paint.Join.ROUND
        strokePaint.strokeCap = Paint.Cap.ROUND
        strokePaint.strokeWidth = (effectiveStyle.strokeWidthDp.coerceIn(0f, 16f) * refScale)

        bgPaint.reset()
        bgPaint.flags = Paint.ANTI_ALIAS_FLAG
        bgPaint.style = Paint.Style.FILL

        val spaceWidth = fillPaint.measureText(" ")
        val maxLineWidthAllowed = videoRect.width() * 0.88f

        // Measure words with text case applied
        val measuredWords = words.mapIndexed { idx, w ->
            val display = CaptionWordTimingEngine.applyTextCase(w.text, effectiveStyle.textCase)
            MeasuredWord(
                index = idx,
                text = display,
                width = fillPaint.measureText(display),
                isActive = idx == state.activeWordIndex
            )
        }

        // Wrap words into balanced lines
        val lines = mutableListOf<MeasuredLine>()
        val curLine = mutableListOf<MeasuredWord>()
        var curWidth = 0f

        for (mw in measuredWords) {
            val candidateWidth = if (curLine.isEmpty()) mw.width else curWidth + spaceWidth + mw.width
            if (curLine.isNotEmpty() && candidateWidth > maxLineWidthAllowed) {
                lines.add(MeasuredLine(curLine.toList(), curWidth))
                curLine.clear()
                curLine.add(mw)
                curWidth = mw.width
            } else {
                curLine.add(mw)
                curWidth = candidateWidth
            }
        }
        if (curLine.isNotEmpty()) {
            lines.add(MeasuredLine(curLine.toList(), curWidth))
        }
        if (lines.isEmpty()) return

        val fm = fillPaint.fontMetrics
        val glyphHeight = fm.descent - fm.ascent
        val lineGap = glyphHeight * 0.24f
        val lineStride = glyphHeight + lineGap
        val totalTextHeight = lines.size * glyphHeight + (lines.size - 1) * lineGap
        val maxBlockWidth = lines.maxOf { it.totalWidth }

        val padX = effectiveStyle.backgroundPaddingHorizontalDp.coerceIn(0f, 36f) * refScale
        val padY = effectiveStyle.backgroundPaddingVerticalDp.coerceIn(0f, 28f) * refScale
        val blockW = maxBlockWidth + padX * 2f
        val blockH = totalTextHeight + padY * 2f

        // Anchor (refX, refY) for center of caption block
        val rectL = videoRect.left
        val rectT = videoRect.top
        val rectW = videoRect.width()
        val rectH = videoRect.height()

        val marginX = 18f * refScale
        val marginY = 28f * refScale

        val refX: Float
        val refY: Float
        val alignLeft: Boolean
        val alignRight: Boolean

        if (effectiveRelX != null && effectiveRelY != null) {
            refX = rectL + (effectiveRelX * rectW)
            refY = rectT + (effectiveRelY * rectH)
            alignLeft = false
            alignRight = false
        } else {
            val pos = subOp.position
            alignLeft = pos == TextPosition.TOP_LEFT || pos == TextPosition.CENTER_LEFT || pos == TextPosition.BOTTOM_LEFT
            alignRight = pos == TextPosition.TOP_RIGHT || pos == TextPosition.CENTER_RIGHT || pos == TextPosition.BOTTOM_RIGHT

            refX = when {
                alignLeft -> rectL + marginX + blockW / 2f
                alignRight -> rectL + rectW - marginX - blockW / 2f
                else -> rectL + rectW / 2f
            }
            refY = when (pos) {
                TextPosition.TOP_LEFT, TextPosition.TOP_CENTER, TextPosition.CENTER_TOP, TextPosition.TOP_RIGHT ->
                    rectT + marginY + blockH / 2f
                TextPosition.CENTER_LEFT, TextPosition.CENTER, TextPosition.CENTER_RIGHT ->
                    rectT + rectH / 2f
                else ->
                    rectT + rectH - marginY - blockH / 2f
            }
        }

        val blockRect = RectF(
            refX - blockW / 2f,
            refY - blockH / 2f,
            refX + blockW / 2f,
            refY + blockH / 2f
        )
        outBounds?.set(blockRect)

        // 1. Background container box
        if (effectiveStyle.hasBackgroundBox()) {
            val bgBase = parseColorSafe(effectiveStyle.backgroundColor, Color.BLACK)
            bgPaint.color = applyAlpha(bgBase, effectiveStyle.backgroundOpacity)
            val bgRadius = effectiveStyle.backgroundCornerRadiusDp.coerceIn(0f, 36f) * refScale
            canvas.drawRoundRect(blockRect, bgRadius, bgRadius, bgPaint)
        }

        val baseTextColor = parseColorSafe(effectiveStyle.textColor, Color.WHITE)
        val activeColor = parseColorSafe(effectiveStyle.activeWordColor, Color.YELLOW)
        val pillColor = parseColorSafe(effectiveStyle.highlightColor, Color.MAGENTA)
        val strokeBaseColor = parseColorSafe(effectiveStyle.strokeColor, Color.BLACK)
        val glowBaseColor = parseColorSafe(effectiveStyle.glowColor, Color.CYAN)

        val pillPadX = 6f * refScale
        val pillPadY = 3f * refScale
        val pillRadius = effectiveStyle.highlightCornerRadiusDp.coerceIn(0f, 36f) * refScale

        val useActiveTextColor =
            effectiveStyle.highlightStyle == CaptionHighlightStyle.TEXT_COLOR ||
                effectiveStyle.highlightStyle == CaptionHighlightStyle.BOTH
        val useHighlightPill =
            effectiveStyle.highlightStyle == CaptionHighlightStyle.HIGHLIGHT_PILL ||
                effectiveStyle.highlightStyle == CaptionHighlightStyle.BOTH

        // Starting baseline for line 0
        var lineTop = blockRect.top + padY
        for (line in lines) {
            val baselineY = lineTop - fm.ascent
            var wordX = when {
                alignLeft -> blockRect.left + padX
                alignRight -> blockRect.right - padX - line.totalWidth
                else -> refX - line.totalWidth / 2f
            }

            for (mw in line.words) {
                val wordCenterX = wordX + mw.width / 2f
                val wordCenterY = lineTop + glyphHeight / 2f

                // Compute smooth Pop scale for the active spoken word
                val wordScale = if (mw.isActive && effectiveStyle.wordAnimation == CaptionWordAnimation.POP) {
                    val peak = effectiveStyle.activeWordScale.coerceIn(1.0f, 1.38f)
                    val p = state.activeWordProgress.coerceIn(0f, 1f)
                    val curve = if (p < 0.35f) {
                        sin((p / 0.35f) * (Math.PI / 2.0)).toFloat()
                    } else {
                        0.85f + 0.15f * (1f - ((p - 0.35f) / 0.65f))
                    }
                    1f + (peak - 1f) * curve
                } else {
                    1f
                }

                // Compute opacity (with Karaoke Fade dimming unspoken upcoming words)
                val wordOpacity = when {
                    effectiveStyle.wordAnimation == CaptionWordAnimation.KARAOKE_FADE && mw.index > state.activeWordIndex ->
                        (effectiveStyle.textOpacity * 0.45f).coerceIn(0.1f, 1f)
                    else -> effectiveStyle.textOpacity.coerceIn(0f, 1f)
                }

                canvas.save()
                if (wordScale != 1f) {
                    canvas.scale(wordScale, wordScale, wordCenterX, wordCenterY)
                }

                // 2. Active Word Foreground Highlight Pill
                if (mw.isActive && useHighlightPill && effectiveStyle.highlightOpacity > 0.01f) {
                    bgPaint.color = applyAlpha(pillColor, effectiveStyle.highlightOpacity)
                    val pillRect = RectF(
                        wordX - pillPadX,
                        lineTop - pillPadY,
                        wordX + mw.width + pillPadX,
                        lineTop + glyphHeight + pillPadY
                    )
                    canvas.drawRoundRect(pillRect, pillRadius, pillRadius, bgPaint)
                }

                val targetFillColor = if (mw.isActive && useActiveTextColor) activeColor else baseTextColor
                val resolvedFill = applyAlpha(targetFillColor, wordOpacity)

                // 3. Optional Neon Glow pass (HWUI-safe multi-ring halo without GPU shadow-atlas glitches)
                if (effectiveStyle.glowEnabled) {
                    strokePaint.strokeWidth = (effectiveStyle.strokeWidthDp.coerceAtLeast(1.5f) + 5.5f) * refScale
                    strokePaint.color = applyAlpha(glowBaseColor, wordOpacity * 0.32f)
                    canvas.drawText(mw.text, wordX, baselineY, strokePaint)
                    strokePaint.strokeWidth = (effectiveStyle.strokeWidthDp.coerceAtLeast(1.5f) + 2.5f) * refScale
                    strokePaint.color = applyAlpha(glowBaseColor, wordOpacity * 0.55f)
                    canvas.drawText(mw.text, wordX, baselineY, strokePaint)
                    strokePaint.strokeWidth = (effectiveStyle.strokeWidthDp.coerceIn(0f, 16f) * refScale)
                }

                // 4. Optional Drop Shadow pass (crisp offset fill/stroke — zero HWUI setShadowLayer flicker)
                if (effectiveStyle.shadowEnabled && !effectiveStyle.glowEnabled) {
                    val dx = 1.6f * refScale
                    val dy = 2.4f * refScale
                    if (effectiveStyle.strokeWidthDp > 0.1f) {
                        strokePaint.color = applyAlpha(Color.BLACK, wordOpacity * 0.55f)
                        canvas.drawText(mw.text, wordX + dx, baselineY + dy, strokePaint)
                    } else {
                        fillPaint.color = applyAlpha(Color.BLACK, wordOpacity * 0.65f)
                        canvas.drawText(mw.text, wordX + dx, baselineY + dy, fillPaint)
                    }
                }

                // 5. Optional Outline / Stroke pass (with rounded joins)
                if (effectiveStyle.strokeWidthDp > 0.1f) {
                    strokePaint.color = applyAlpha(strokeBaseColor, wordOpacity)
                    canvas.drawText(mw.text, wordX, baselineY, strokePaint)
                }

                // 6. Fill pass
                fillPaint.color = resolvedFill
                canvas.drawText(mw.text, wordX, baselineY, fillPaint)

                canvas.restore()
                wordX += mw.width + spaceWidth
            }

            lineTop += lineStride
        }
    }

    data class RenderedCaptionExport(
        val concatFile: File,
        val workingDir: File,
        val overlayWidth: Int,
        val overlayHeight: Int
    )

    /**
     * Pre-renders all caption word states as transparent RGBA PNG frames + an FFmpeg `ffconcat`
     * manifest so FFmpeg composites the exact Canvas-styled captions in a single `overlay` pass.
     */
    fun renderExportConcatSequence(
        cacheDir: File,
        subOp: EditOperation.AddSubtitles,
        videoWidth: Int,
        videoHeight: Int,
        totalDurationMs: Long
    ): RenderedCaptionExport? {
        if (subOp.cues.isEmpty()) return null
        val style = subOp.resolvedCaptionStyle()
        val shiftedCues = if (style.syncOffsetMs != 0L) {
            subOp.cues.map { cue ->
                // Positive syncOffsetMs makes captions appear earlier (subtracting offset from cue timestamps)
                val shift = -style.syncOffsetMs
                val newStart = (cue.startTimeMs + shift).coerceAtLeast(0L)
                val newEnd = (cue.endTimeMs + shift).coerceAtLeast(newStart + 40L)
                val newWords = cue.words?.map { w ->
                    val ws = (w.startTimeMs + shift).coerceAtLeast(0L)
                    val we = (w.endTimeMs + shift).coerceAtLeast(ws + 30L)
                    w.copy(startTimeMs = ws, endTimeMs = we)
                }
                cue.copy(startTimeMs = newStart, endTimeMs = newEnd, words = newWords)
            }
        } else {
            subOp.cues
        }
        val frames = CaptionWordTimingEngine.buildRenderTimelineFrames(
            cues = shiftedCues,
            displayMode = style.displayMode,
            totalDurationMs = totalDurationMs
        )
        if (frames.isEmpty()) return null

        val safeW = videoWidth.coerceAtLeast(320)
        val safeH = videoHeight.coerceAtLeast(320)
        // Cap offscreen overlay bitmap to max 1080px longest side to stay fast & OOM-safe on 4K videos
        val scaleDown = min(1f, 1080f / maxOf(safeW, safeH).toFloat())
        val overlayW = ((safeW * scaleDown).toInt().coerceAtLeast(320) / 2) * 2
        val overlayH = ((safeH * scaleDown).toInt().coerceAtLeast(320) / 2) * 2

        val workDir = File(cacheDir, "caption_export_${System.currentTimeMillis()}").apply { mkdirs() }
        val bitmap = Bitmap.createBitmap(overlayW, overlayH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val videoRect = RectF(0f, 0f, overlayW.toFloat(), overlayH.toFloat())

        // Write a single reusable blank transparent PNG for silent gaps
        val blankFile = File(workDir, "blank.png")
        bitmap.eraseColor(Color.TRANSPARENT)
        FileOutputStream(blankFile).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }

        val concatSb = StringBuilder()
        concatSb.append("ffconcat version 1.0\n")

        var lastWrittenFile: File = blankFile
        var frameIdx = 0

        for (frame in frames) {
            val durSec = (frame.durationMs / 1000.0).coerceAtLeast(0.02)
            val fileForFrame = if (frame.state == null) {
                blankFile
            } else {
                frameIdx++
                val f = File(workDir, String.format(Locale.US, "cap_%05d.png", frameIdx))
                bitmap.eraseColor(Color.TRANSPARENT)
                drawCaption(
                    canvas = canvas,
                    videoRect = videoRect,
                    state = frame.state,
                    subOp = subOp,
                    style = style
                )
                FileOutputStream(f).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                f
            }

            val escapedPath = fileForFrame.absolutePath.replace("\\", "/").replace("'", "'\\''")
            concatSb.append("file '").append(escapedPath).append("'\n")
            concatSb.append(String.format(Locale.US, "duration %.4f\n", durSec))
            lastWrittenFile = fileForFrame
        }

        // FFmpeg concat demuxer requires repeating the final file entry so its duration is honored
        val finalPath = lastWrittenFile.absolutePath.replace("\\", "/").replace("'", "'\\''")
        concatSb.append("file '").append(finalPath).append("'\n")

        bitmap.recycle()

        val concatFile = File(workDir, "captions.ffconcat")
        concatFile.writeText(concatSb.toString())

        return RenderedCaptionExport(
            concatFile = concatFile,
            workingDir = workDir,
            overlayWidth = overlayW,
            overlayHeight = overlayH
        )
    }
}
