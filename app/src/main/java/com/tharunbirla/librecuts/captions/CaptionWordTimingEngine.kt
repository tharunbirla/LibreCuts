package com.tharunbirla.librecuts.captions

import com.tharunbirla.librecuts.models.CaptionDisplayMode
import com.tharunbirla.librecuts.models.CaptionStyleConfig
import com.tharunbirla.librecuts.models.CaptionTextCase
import com.tharunbirla.librecuts.models.EditOperation
import com.tharunbirla.librecuts.models.SubtitleCue
import com.tharunbirla.librecuts.models.SubtitleWord
import java.util.Locale

data class CaptionDisplayWindow(
    val startTimeMs: Long,
    val endTimeMs: Long,
    val words: List<SubtitleWord>,
    val cueIndex: Int = -1,
    val cueRelativeX: Float? = null,
    val cueRelativeY: Float? = null,
    val cueFontSizeOverride: Int? = null,
    val cueStyleOverride: CaptionStyleConfig? = null
)

data class ActiveCaptionState(
    val window: CaptionDisplayWindow,
    val activeWordIndex: Int,
    val activeWordProgress: Float
)

data class CaptionTimelineFrame(
    val startTimeMs: Long,
    val endTimeMs: Long,
    val state: ActiveCaptionState?
) {
    val durationMs: Long get() = (endTimeMs - startTimeMs).coerceAtLeast(0L)
}

/**
 * Pure Kotlin engine that transforms caption cues into timed display windows
 * (`FULL_SENTENCE`, `THREE_WORDS`, `WORD_BY_WORD`), resolves the active spoken word
 * at any playback timestamp, applies text casing, and builds contiguous frame intervals
 * for pixel-exact FFmpeg export.
 */
object CaptionWordTimingEngine {

    fun applyTextCase(text: String, textCase: CaptionTextCase): String = when (textCase) {
        CaptionTextCase.NORMAL -> text
        CaptionTextCase.UPPERCASE -> text.uppercase(Locale.getDefault())
        CaptionTextCase.LOWERCASE -> text.lowercase(Locale.getDefault())
        CaptionTextCase.TITLE_CASE -> toTitleCase(text)
    }

    private fun toTitleCase(input: String): String {
        if (input.isEmpty()) return input
        val sb = StringBuilder(input.length)
        var capitalizeNext = true
        for (ch in input) {
            when {
                ch.isWhitespace() -> {
                    sb.append(ch)
                    capitalizeNext = true
                }
                capitalizeNext && ch.isLetter() -> {
                    sb.append(ch.titlecaseChar())
                    capitalizeNext = false
                }
                else -> {
                    sb.append(ch.lowercaseChar())
                    if (ch == '-' || ch == '/') capitalizeNext = true
                }
            }
        }
        return sb.toString()
    }

    /**
     * Resolves exact word-level timings for [cue].
     * Uses real transcript/Whisper word timestamps when present and aligned with [cue.text];
     * otherwise computes natural character-weighted word timings across the cue duration.
     */
    fun resolveWordsForCue(cue: SubtitleCue): List<SubtitleWord> {
        val rawTokens = cue.text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (rawTokens.isEmpty()) return emptyList()

        val provided = cue.words
        if (!provided.isNullOrEmpty() && provided.size == rawTokens.size) {
            return provided.mapIndexed { idx, w ->
                val start = w.startTimeMs.coerceIn(cue.startTimeMs, cue.endTimeMs)
                val end = w.endTimeMs.coerceIn(start, cue.endTimeMs).coerceAtLeast(start + 1L)
                SubtitleWord(
                    text = rawTokens[idx],
                    startTimeMs = start,
                    endTimeMs = end
                )
            }
        }

        val totalDur = (cue.endTimeMs - cue.startTimeMs).coerceAtLeast(rawTokens.size.toLong())
        val weights = rawTokens.map { word ->
            val base = word.length.coerceAtLeast(2).toDouble()
            val pauseBonus = when {
                word.endsWith(".") || word.endsWith("?") || word.endsWith("!") -> 1.6
                word.endsWith(",") || word.endsWith(";") || word.endsWith(":") -> 0.8
                else -> 0.0
            }
            base + pauseBonus
        }
        val totalWeight = weights.sum().coerceAtLeast(1.0)

        var cursor = cue.startTimeMs
        val result = ArrayList<SubtitleWord>(rawTokens.size)
        for (i in rawTokens.indices) {
            val isLast = i == rawTokens.lastIndex
            val slice = if (isLast) {
                (cue.endTimeMs - cursor).coerceAtLeast(1L)
            } else {
                ((weights[i] / totalWeight) * totalDur).toLong().coerceAtLeast(1L)
            }
            val end = if (isLast) cue.endTimeMs.coerceAtLeast(cursor + 1L) else (cursor + slice).coerceAtMost(cue.endTimeMs)
            result.add(SubtitleWord(rawTokens[i], cursor, end.coerceAtLeast(cursor + 1L)))
            cursor = end
        }
        return result
    }

    fun buildDisplayWindows(
        cues: List<SubtitleCue>,
        displayMode: CaptionDisplayMode
    ): List<CaptionDisplayWindow> {
        if (cues.isEmpty()) return emptyList()
        val windows = mutableListOf<CaptionDisplayWindow>()

        val indexedSorted = cues.withIndex().sortedBy { it.value.startTimeMs }
        for ((originalIndex, cue) in indexedSorted) {
            val words = resolveWordsForCue(cue)
            if (words.isEmpty()) continue
            val effectiveMode = cue.styleOverride?.displayMode ?: displayMode

            when (effectiveMode) {
                CaptionDisplayMode.FULL_SENTENCE -> {
                    windows.add(
                        CaptionDisplayWindow(
                            startTimeMs = cue.startTimeMs,
                            endTimeMs = cue.endTimeMs.coerceAtLeast(cue.startTimeMs + 1L),
                            words = words,
                            cueIndex = originalIndex,
                            cueRelativeX = cue.relativeX,
                            cueRelativeY = cue.relativeY,
                            cueFontSizeOverride = cue.fontSizeOverride,
                            cueStyleOverride = cue.styleOverride
                        )
                    )
                }
                CaptionDisplayMode.THREE_WORDS -> {
                    val chunks = words.chunked(3)
                    for ((chunkIdx, chunk) in chunks.withIndex()) {
                        val start = if (chunkIdx == 0) cue.startTimeMs else chunk.first().startTimeMs
                        val end = if (chunkIdx == chunks.lastIndex) {
                            cue.endTimeMs
                        } else {
                            chunks[chunkIdx + 1].first().startTimeMs
                        }.coerceAtLeast(start + 1L)
                        windows.add(
                            CaptionDisplayWindow(
                                startTimeMs = start,
                                endTimeMs = end,
                                words = chunk,
                                cueIndex = originalIndex,
                                cueRelativeX = cue.relativeX,
                                cueRelativeY = cue.relativeY,
                                cueFontSizeOverride = cue.fontSizeOverride,
                                cueStyleOverride = cue.styleOverride
                            )
                        )
                    }
                }
                CaptionDisplayMode.WORD_BY_WORD -> {
                    for ((wordIdx, word) in words.withIndex()) {
                        val start = if (wordIdx == 0) cue.startTimeMs else word.startTimeMs
                        val end = if (wordIdx == words.lastIndex) {
                            cue.endTimeMs
                        } else {
                            words[wordIdx + 1].startTimeMs
                        }.coerceAtLeast(start + 1L)
                        windows.add(
                            CaptionDisplayWindow(
                                startTimeMs = start,
                                endTimeMs = end,
                                words = listOf(word),
                                cueIndex = originalIndex,
                                cueRelativeX = cue.relativeX,
                                cueRelativeY = cue.relativeY,
                                cueFontSizeOverride = cue.fontSizeOverride,
                                cueStyleOverride = cue.styleOverride
                            )
                        )
                    }
                }
            }
        }

        // Guarantee non-overlapping windows
        for (i in 0 until windows.size - 1) {
            if (windows[i].endTimeMs > windows[i + 1].startTimeMs) {
                windows[i] = windows[i].copy(endTimeMs = windows[i + 1].startTimeMs)
            }
        }
        return windows.filter { it.endTimeMs > it.startTimeMs }
    }

    fun resolveActiveState(
        cues: List<SubtitleCue>,
        timeMs: Long,
        displayMode: CaptionDisplayMode
    ): ActiveCaptionState? {
        val windows = buildDisplayWindows(cues, displayMode)
        return resolveActiveStateFromWindows(windows, timeMs)
    }

    fun resolveActiveStateFromWindows(
        windows: List<CaptionDisplayWindow>,
        timeMs: Long
    ): ActiveCaptionState? {
        val window = windows.firstOrNull { timeMs in it.startTimeMs until it.endTimeMs }
            ?: windows.firstOrNull { timeMs == it.endTimeMs && it.endTimeMs > it.startTimeMs }
            ?: return null

        val words = window.words
        if (words.isEmpty()) return null

        var activeIdx = words.indexOfFirst { timeMs in it.startTimeMs until it.endTimeMs }
        if (activeIdx < 0) {
            activeIdx = when {
                timeMs < words.first().startTimeMs -> 0
                else -> words.indexOfLast { timeMs >= it.startTimeMs }.coerceAtLeast(0)
            }
        }

        val w = words[activeIdx]
        val wDur = (w.endTimeMs - w.startTimeMs).coerceAtLeast(1L)
        val progress = ((timeMs - w.startTimeMs).toFloat() / wDur.toFloat()).coerceIn(0f, 1f)
        return ActiveCaptionState(
            window = window,
            activeWordIndex = activeIdx,
            activeWordProgress = progress
        )
    }

    /**
     * Builds a strictly contiguous list of frames across [0, totalDurationMs] where each frame
     * corresponds to either silence (`state == null`) or a single active-word state.
     * Used for pixel-exact FFmpeg `concat` overlay export.
     */
    fun buildRenderTimelineFrames(
        cues: List<SubtitleCue>,
        displayMode: CaptionDisplayMode,
        totalDurationMs: Long
    ): List<CaptionTimelineFrame> {
        val windows = buildDisplayWindows(cues, displayMode)
        if (windows.isEmpty()) return emptyList()

        val maxEnd = maxOf(totalDurationMs, windows.last().endTimeMs)
        val rawFrames = mutableListOf<CaptionTimelineFrame>()
        var cursorMs = 0L

        for (window in windows) {
            if (window.startTimeMs > cursorMs) {
                rawFrames.add(CaptionTimelineFrame(cursorMs, window.startTimeMs, null))
            }
            val words = window.words
            for ((idx, word) in words.withIndex()) {
                val segStart = if (idx == 0) maxOf(cursorMs, window.startTimeMs) else maxOf(cursorMs, word.startTimeMs)
                val segEnd = if (idx == words.lastIndex) {
                    window.endTimeMs
                } else {
                    words[idx + 1].startTimeMs.coerceIn(segStart, window.endTimeMs)
                }
                if (segEnd > segStart) {
                    rawFrames.add(
                        CaptionTimelineFrame(
                            startTimeMs = segStart,
                            endTimeMs = segEnd,
                            state = ActiveCaptionState(
                                window = window,
                                activeWordIndex = idx,
                                activeWordProgress = 0.35f // Peak pop state for crisp static word frames
                            )
                        )
                    )
                    cursorMs = segEnd
                }
            }
            cursorMs = maxOf(cursorMs, window.endTimeMs)
        }

        if (cursorMs < maxEnd) {
            rawFrames.add(CaptionTimelineFrame(cursorMs, maxEnd, null))
        }

        return rawFrames.filter { it.durationMs > 0L }
    }

    /**
     * Rescales [cue] and its per-word timings proportionally when trimmed on the timeline.
     */
    fun rescaleCueTiming(cue: SubtitleCue, newStartMs: Long, newEndMs: Long): SubtitleCue {
        val safeStart = newStartMs.coerceAtLeast(0L)
        val safeEnd = newEndMs.coerceAtLeast(safeStart + 120L)
        val oldDur = (cue.endTimeMs - cue.startTimeMs).coerceAtLeast(1L).toDouble()
        val newDur = (safeEnd - safeStart).toDouble()
        val rescaledWords = cue.words?.map { w ->
            val relS = ((w.startTimeMs - cue.startTimeMs).toDouble() / oldDur).coerceIn(0.0, 1.0)
            val relE = ((w.endTimeMs - cue.startTimeMs).toDouble() / oldDur).coerceIn(relS, 1.0)
            val ws = safeStart + (relS * newDur).toLong()
            val we = (safeStart + (relE * newDur).toLong()).coerceAtLeast(ws + 30L).coerceAtMost(safeEnd)
            w.copy(startTimeMs = ws.coerceAtMost(safeEnd - 30L).coerceAtLeast(safeStart), endTimeMs = we)
        }
        return cue.copy(startTimeMs = safeStart, endTimeMs = safeEnd, words = rescaledWords)
    }

    /**
     * Shifts [cue] and all its per-word timings by [deltaMs] while keeping duration exact.
     */
    fun shiftCueTiming(cue: SubtitleCue, deltaMs: Long, minStartMs: Long = 0L, maxEndMs: Long = Long.MAX_VALUE): SubtitleCue {
        val dur = (cue.endTimeMs - cue.startTimeMs).coerceAtLeast(120L)
        val targetStart = (cue.startTimeMs + deltaMs).coerceIn(minStartMs, (maxEndMs - dur).coerceAtLeast(minStartMs))
        val actualDelta = targetStart - cue.startTimeMs
        val shiftedWords = cue.words?.map { w ->
            val ws = (w.startTimeMs + actualDelta).coerceAtLeast(targetStart)
            val we = (w.endTimeMs + actualDelta).coerceAtLeast(ws + 30L).coerceAtMost(targetStart + dur)
            w.copy(startTimeMs = ws, endTimeMs = we)
        }
        return cue.copy(startTimeMs = targetStart, endTimeMs = targetStart + dur, words = shiftedWords)
    }

    /**
     * Splits the caption chunk at [cueIndex] into two chunks at [splitTimeMs] (splitting words cleanly).
     * Returns null if the chunk cannot be split meaningfully (e.g. only 1 word or playhead outside bounds).
     */
    fun splitCueAt(cues: List<SubtitleCue>, cueIndex: Int, splitTimeMs: Long): List<SubtitleCue>? {
        if (cueIndex !in cues.indices) return null
        val cue = cues[cueIndex]
        val words = resolveWordsForCue(cue)
        if (words.size < 2) return null

        val clampedSplit = splitTimeMs.coerceIn(cue.startTimeMs + 80L, cue.endTimeMs - 80L)
        if (clampedSplit <= cue.startTimeMs || clampedSplit >= cue.endTimeMs) return null

        // Pick split word boundary closest to playhead (guaranteeing >=1 word on each side)
        var splitWordIdx = words.indexOfFirst { (it.startTimeMs + it.endTimeMs) / 2L >= clampedSplit }
        if (splitWordIdx <= 0) splitWordIdx = 1
        if (splitWordIdx >= words.size) splitWordIdx = words.size - 1

        val leftWords = words.subList(0, splitWordIdx)
        val rightWords = words.subList(splitWordIdx, words.size)
        val midTime = rightWords.first().startTimeMs.coerceIn(cue.startTimeMs + 80L, cue.endTimeMs - 80L)

        val leftCue = cue.copy(
            startTimeMs = cue.startTimeMs,
            endTimeMs = midTime,
            text = leftWords.joinToString(" ") { it.text },
            words = leftWords.map { w ->
                w.copy(
                    startTimeMs = w.startTimeMs.coerceIn(cue.startTimeMs, midTime - 20L),
                    endTimeMs = w.endTimeMs.coerceIn(w.startTimeMs.coerceAtLeast(cue.startTimeMs) + 20L, midTime)
                )
            }
        )
        val rightCue = cue.copy(
            startTimeMs = midTime,
            endTimeMs = cue.endTimeMs,
            text = rightWords.joinToString(" ") { it.text },
            words = rightWords.map { w ->
                w.copy(
                    startTimeMs = w.startTimeMs.coerceIn(midTime, cue.endTimeMs - 20L),
                    endTimeMs = w.endTimeMs.coerceIn(w.startTimeMs.coerceAtLeast(midTime) + 20L, cue.endTimeMs)
                )
            }
        )

        val updated = cues.toMutableList()
        updated[cueIndex] = leftCue
        updated.add(cueIndex + 1, rightCue)
        return updated
    }

    /**
     * Applies position/font-size changes either globally (Apply to all = ON, clearing per-chunk overrides)
     * or only to [selectedCueIndex] (Apply to all = OFF).
     */
    fun applyTransformToSubtitles(
        op: EditOperation.AddSubtitles,
        selectedCueIndex: Int?,
        applyToAll: Boolean,
        relativeX: Float?,
        relativeY: Float?,
        fontSize: Int?
    ): EditOperation.AddSubtitles {
        if (applyToAll || selectedCueIndex == null || selectedCueIndex !in op.cues.indices) {
            val clearedCues = op.cues.map { cue ->
                cue.copy(
                    relativeX = if (relativeX != null) null else cue.relativeX,
                    relativeY = if (relativeY != null) null else cue.relativeY,
                    fontSizeOverride = if (fontSize != null) null else cue.fontSizeOverride
                )
            }
            return op.copy(
                relativeX = relativeX ?: op.relativeX,
                relativeY = relativeY ?: op.relativeY,
                fontSize = fontSize ?: op.fontSize,
                cues = clearedCues
            )
        } else {
            val updatedCues = op.cues.toMutableList()
            val target = updatedCues[selectedCueIndex]
            updatedCues[selectedCueIndex] = target.copy(
                relativeX = relativeX ?: target.relativeX,
                relativeY = relativeY ?: target.relativeY,
                fontSizeOverride = fontSize ?: target.fontSizeOverride
            )
            return op.copy(cues = updatedCues)
        }
    }

    /**
     * Applies style (template/colors/opacity/rounding/case/etc.) either globally (Apply to all = ON,
     * clearing per-chunk style overrides) or only to [selectedCueIndex] (Apply to all = OFF).
     */
    fun applyStyleToSubtitles(
        op: EditOperation.AddSubtitles,
        selectedCueIndex: Int?,
        applyToAll: Boolean,
        newStyle: CaptionStyleConfig,
        newFontSize: Int? = null
    ): EditOperation.AddSubtitles {
        if (applyToAll || selectedCueIndex == null || selectedCueIndex !in op.cues.indices) {
            val clearedCues = op.cues.map { cue ->
                cue.copy(
                    styleOverride = null,
                    fontSizeOverride = if (newFontSize != null) null else cue.fontSizeOverride
                )
            }
            return op.copy(
                color = newStyle.textColor,
                backgroundColor = if (newStyle.hasBackgroundBox()) newStyle.backgroundColor else "none",
                fontSize = newFontSize ?: op.fontSize,
                captionStyle = newStyle,
                cues = clearedCues
            )
        } else {
            val updatedCues = op.cues.toMutableList()
            val target = updatedCues[selectedCueIndex]
            updatedCues[selectedCueIndex] = target.copy(
                styleOverride = newStyle,
                fontSizeOverride = newFontSize ?: target.fontSizeOverride
            )
            return op.copy(cues = updatedCues)
        }
    }
}
