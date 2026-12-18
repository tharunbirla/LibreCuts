package com.tharunbirla.librecuts.ai.compiler

import com.tharunbirla.librecuts.models.SubtitleCue
import com.tharunbirla.librecuts.models.TimeRange
import com.tharunbirla.librecuts.models.TranscriptToken
import com.tharunbirla.librecuts.models.TranscriptTokenKind
import java.util.Locale

/**
 * Bidirectional coordinate mapper between original source media timestamps (sourceMs)
 * and the post-cut edited timeline timestamps (timelineMs).
 */
class TimelineTimeMapper(
    val keptSegments: List<TimeRange>
) {
    private data class SegmentMapping(
        val sourceStartMs: Long,
        val sourceEndMs: Long,
        val timelineStartMs: Long,
        val timelineEndMs: Long
    )

    private val mappings: List<SegmentMapping>
    val totalEditedDurationMs: Long

    init {
        val list = mutableListOf<SegmentMapping>()
        var timelineCursor = 0L
        for (seg in keptSegments) {
            val dur = seg.durationMs
            if (dur <= 0L) continue
            list.add(
                SegmentMapping(
                    sourceStartMs = seg.startMs,
                    sourceEndMs = seg.endMs,
                    timelineStartMs = timelineCursor,
                    timelineEndMs = timelineCursor + dur
                )
            )
            timelineCursor += dur
        }
        mappings = list
        totalEditedDurationMs = timelineCursor
    }

    /**
     * Maps a source media timestamp to the edited timeline timestamp, or null if it falls inside a cut.
     */
    fun sourceToTimeline(sourceMs: Long): Long? {
        for (m in mappings) {
            if (sourceMs in m.sourceStartMs..m.sourceEndMs) {
                return m.timelineStartMs + (sourceMs - m.sourceStartMs)
            }
        }
        return null
    }

    /**
     * Maps a source timestamp to the nearest valid edited timeline timestamp (for seeking clicked words).
     */
    fun sourceToNearestTimeline(sourceMs: Long): Long {
        if (mappings.isEmpty()) return 0L
        sourceToTimeline(sourceMs)?.let { return it }

        var nearestTimeline = 0L
        var bestDist = Long.MAX_VALUE
        for (m in mappings) {
            val dStart = kotlin.math.abs(sourceMs - m.sourceStartMs)
            if (dStart < bestDist) {
                bestDist = dStart
                nearestTimeline = m.timelineStartMs
            }
            val dEnd = kotlin.math.abs(sourceMs - m.sourceEndMs)
            if (dEnd < bestDist) {
                bestDist = dEnd
                nearestTimeline = m.timelineEndMs
            }
        }
        return nearestTimeline
    }

    /**
     * Maps the current ExoPlayer edited timeline playback position back to source media time
     * so the Descript-style Transcript Editor highlights the exact spoken word in real time.
     */
    fun timelineToSource(timelineMs: Long): Long {
        if (mappings.isEmpty()) return timelineMs.coerceAtLeast(0L)
        for (m in mappings) {
            if (timelineMs in m.timelineStartMs..m.timelineEndMs) {
                return m.sourceStartMs + (timelineMs - m.timelineStartMs)
            }
        }
        val last = mappings.last()
        return if (timelineMs <= 0L) mappings.first().sourceStartMs else last.sourceEndMs
    }

    /**
     * Groups active (non-deleted) spoken words into readable, perfectly post-cut synced SubtitleCues.
     */
    fun remapSubtitles(
        tokens: List<TranscriptToken>,
        maxWordsPerCue: Int = 7,
        maxCharsPerCue: Int = 38,
        maxGapMs: Long = 600L
    ): List<SubtitleCue> {
        data class MappedWord(val text: String, val startMs: Long, val endMs: Long)

        val mappedWords = mutableListOf<MappedWord>()
        for (token in tokens) {
            if (token.isDeleted || token.kind == TranscriptTokenKind.SILENCE) continue
            val cleanText = token.text.trim()
            if (cleanText.isEmpty()) continue

            val midTimeline = sourceToTimeline(token.midpointMs) ?: continue
            val mappedStart = sourceToTimeline(token.sourceStartMs) ?: (midTimeline - token.durationMs / 2).coerceAtLeast(0L)
            val mappedEnd = (sourceToTimeline(token.sourceEndMs) ?: (midTimeline + token.durationMs / 2))
                .coerceAtLeast(mappedStart + 80L)
            mappedWords.add(MappedWord(cleanText, mappedStart, mappedEnd))
        }

        if (mappedWords.isEmpty()) return emptyList()

        val cues = mutableListOf<SubtitleCue>()
        val group = mutableListOf<MappedWord>()
        var charLen = 0

        fun flushGroup() {
            if (group.isEmpty()) return
            val text = group.joinToString(" ") { it.text }
            val start = group.first().startMs
            val end = group.last().endMs.coerceAtLeast(start + 200L)
            val wordTimings = group.map { w ->
                com.tharunbirla.librecuts.models.SubtitleWord(
                    text = w.text,
                    startTimeMs = w.startMs,
                    endTimeMs = w.endMs.coerceAtLeast(w.startMs + 60L)
                )
            }
            cues.add(SubtitleCue(start, end, text, wordTimings))
            group.clear()
            charLen = 0
        }

        for (w in mappedWords) {
            val gap = if (group.isNotEmpty()) w.startMs - group.last().endMs else 0L
            val endsSentence = group.isNotEmpty() && group.last().text.let {
                it.endsWith(".") || it.endsWith("?") || it.endsWith("!")
            }
            val wouldExceed = group.size >= maxWordsPerCue ||
                (charLen + w.text.length + 1 > maxCharsPerCue && group.isNotEmpty()) ||
                gap > maxGapMs ||
                endsSentence

            if (wouldExceed) {
                flushGroup()
            }
            group.add(w)
            charLen += w.text.length + 1
        }
        flushGroup()

        // Ensure strictly non-overlapping sequential cues
        for (i in 0 until cues.size - 1) {
            if (cues[i].endTimeMs > cues[i + 1].startTimeMs) {
                cues[i] = cues[i].copy(endTimeMs = cues[i + 1].startTimeMs)
            }
        }
        return cues
    }

    companion object {
        fun formatSrt(cues: List<SubtitleCue>): String {
            val sb = StringBuilder()
            cues.forEachIndexed { idx, cue ->
                sb.append(idx + 1).append("\n")
                sb.append(formatSrtTimestamp(cue.startTimeMs))
                    .append(" --> ")
                    .append(formatSrtTimestamp(cue.endTimeMs))
                    .append("\n")
                sb.append(cue.text).append("\n\n")
            }
            return sb.toString()
        }

        private fun formatSrtTimestamp(ms: Long): String {
            val clamped = ms.coerceAtLeast(0L)
            val hours = clamped / 3_600_000L
            val minutes = (clamped % 3_600_000L) / 60_000L
            val seconds = (clamped % 60_000L) / 1_000L
            val millis = clamped % 1_000L
            return String.format(Locale.US, "%02d:%02d:%02d,%03d", hours, minutes, seconds, millis)
        }
    }
}
