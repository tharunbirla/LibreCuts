package com.tharunbirla.librecuts.ai.dsp

import com.tharunbirla.librecuts.models.TimeRange

/**
 * Snaps AI- or transcript-proposed cut intervals onto real low-energy acoustic boundaries
 * and applies breathing-room padding so words and plosives are never clipped mid-syllable.
 */
object BoundarySnapper {

    data class SnapConfig(
        val preSpeechPaddingMs: Long = 70L,
        val postSpeechPaddingMs: Long = 70L,
        val snapSearchRadiusMs: Long = 280L,
        val speechThresholdDb: Float = -35f,
        val minCutDurationMs: Long = 120L,
        val minKeepDurationMs: Long = 200L
    )

    /**
     * Given raw [cutIntervals] (regions to DELETE) in source media time, snaps their boundaries
     * against [envelope] (when available), adds pre/post speech padding, merges overlapping cuts,
     * and eliminates tiny leftover speech fragments below [SnapConfig.minKeepDurationMs].
     */
    fun refineCutIntervals(
        rawCuts: List<TimeRange>,
        totalDurationMs: Long,
        envelope: AudioEnergyEnvelope? = null,
        config: SnapConfig = SnapConfig()
    ): List<TimeRange> {
        if (rawCuts.isEmpty() || totalDurationMs <= 0L) return emptyList()

        // 1. Clamp and merge overlapping raw cuts first
        val mergedRaw = mergeRanges(
            rawCuts.mapNotNull { range ->
                val s = range.startMs.coerceIn(0L, totalDurationMs)
                val e = range.endMs.coerceIn(0L, totalDurationMs)
                if (e > s) TimeRange(s, e) else null
            }
        )

        // 2. Snap each cut's edges into quiet valleys and shrink inward by padding so kept speech gets breathing room
        val snapped = mutableListOf<TimeRange>()
        for (raw in mergedRaw) {
            val anchoredStart = if (envelope != null && raw.startMs > 0L) {
                findQuietValleyNear(
                    envelope = envelope,
                    targetMs = raw.startMs,
                    minBoundMs = (raw.startMs - config.snapSearchRadiusMs).coerceAtLeast(0L),
                    maxBoundMs = (raw.startMs + config.snapSearchRadiusMs).coerceAtMost(raw.endMs),
                    preferLater = true // stay after the previous spoken word finishes
                )
            } else {
                raw.startMs
            }

            val anchoredEnd = if (envelope != null && raw.endMs < totalDurationMs) {
                findQuietValleyNear(
                    envelope = envelope,
                    targetMs = raw.endMs,
                    minBoundMs = (raw.endMs - config.snapSearchRadiusMs).coerceAtLeast(anchoredStart),
                    maxBoundMs = (raw.endMs + config.snapSearchRadiusMs).coerceAtMost(totalDurationMs),
                    preferLater = false // stop before the next spoken word starts
                )
            } else {
                raw.endMs
            }

            // Apply breathing room for kept speech adjacent to the cut
            val paddedStart = if (raw.startMs <= 0L) 0L else (anchoredStart + config.postSpeechPaddingMs)
            val paddedEnd = if (raw.endMs >= totalDurationMs) totalDurationMs else (anchoredEnd - config.preSpeechPaddingMs)

            if (paddedEnd - paddedStart >= config.minCutDurationMs) {
                snapped.add(TimeRange(paddedStart.coerceIn(0L, totalDurationMs), paddedEnd.coerceIn(0L, totalDurationMs)))
            }
        }

        if (snapped.isEmpty()) return emptyList()

        // 3. Merge cuts separated by tiny fragments shorter than minKeepDurationMs
        val coalesced = mergeRanges(snapped)
        val result = mutableListOf<TimeRange>()
        for (cut in coalesced) {
            if (result.isEmpty()) {
                result.add(cut)
            } else {
                val prev = result.last()
                val gapBetween = cut.startMs - prev.endMs
                if (gapBetween < config.minKeepDurationMs) {
                    result[result.lastIndex] = TimeRange(prev.startMs, cut.endMs)
                } else {
                    result.add(cut)
                }
            }
        }

        // Guard: never delete 100% of the video
        val totalCutMs = result.sumOf { it.durationMs }
        if (totalCutMs >= totalDurationMs - config.minKeepDurationMs) {
            return emptyList()
        }

        return result
    }

    /**
     * Finds the lowest-energy frame in [minBoundMs, maxBoundMs] using a 3-frame smoothed average
     * so single-sample dips don't fool the snapper.
     */
    internal fun findQuietValleyNear(
        envelope: AudioEnergyEnvelope,
        targetMs: Long,
        minBoundMs: Long,
        maxBoundMs: Long,
        preferLater: Boolean
    ): Long {
        if (envelope.frameCount == 0 || maxBoundMs <= minBoundMs) return targetMs
        val startIdx = envelope.indexForMs(minBoundMs)
        val endIdx = envelope.indexForMs(maxBoundMs)
        if (endIdx <= startIdx) return targetMs

        var bestIdx = envelope.indexForMs(targetMs).coerceIn(startIdx, endIdx)
        var bestScore = Float.MAX_VALUE
        val targetIdx = bestIdx

        for (i in startIdx..endIdx) {
            val prev = envelope.rmsDbFrames[(i - 1).coerceAtLeast(0)]
            val curr = envelope.rmsDbFrames[i]
            val next = envelope.rmsDbFrames[(i + 1).coerceAtMost(envelope.frameCount - 1)]
            val smoothedDb = (prev + curr + next) / 3f

            // Gentle distance penalty (0.08 dB per 10ms) keeps cuts close to the intended word edge
            // unless there is a meaningfully quieter valley nearby.
            val distFrames = kotlin.math.abs(i - targetIdx)
            val directionBias = if (preferLater && i >= targetIdx) -0.25f else if (!preferLater && i <= targetIdx) -0.25f else 0f
            val score = smoothedDb + (distFrames * 0.08f) + directionBias

            if (score < bestScore) {
                bestScore = score
                bestIdx = i
            }
        }

        return envelope.msForIndex(bestIdx).coerceIn(minBoundMs, maxBoundMs)
    }

    fun mergeRanges(ranges: List<TimeRange>): List<TimeRange> {
        if (ranges.size <= 1) return ranges
        val sorted = ranges.sortedBy { it.startMs }
        val merged = mutableListOf(sorted.first())
        for (i in 1 until sorted.size) {
            val curr = sorted[i]
            val last = merged.last()
            if (curr.startMs <= last.endMs) {
                merged[merged.lastIndex] = TimeRange(last.startMs, maxOf(last.endMs, curr.endMs))
            } else {
                merged.add(curr)
            }
        }
        return merged
    }
}
