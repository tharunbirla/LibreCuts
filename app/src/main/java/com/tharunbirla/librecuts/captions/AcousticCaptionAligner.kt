package com.tharunbirla.librecuts.captions

import com.tharunbirla.librecuts.ai.dsp.AudioEnergyEnvelope
import com.tharunbirla.librecuts.models.SubtitleCue
import com.tharunbirla.librecuts.models.SubtitleWord

/**
 * Pure-Kotlin on-device acoustic aligner using `SilenceDetector`'s 10ms RMS energy envelope.
 * - Trims silent lead-in / trailing drift on phrase cues (Gemini Flash / imported SRT).
 * - Projects words strictly across active vocal energy frames (skipping internal pauses/breaths).
 * - Snaps inter-word transitions to local RMS energy dips (syllable valleys) for tighter karaoke sync.
 * - Preserves exact word timestamps when already provided by Whisper / Gemini Transcribe 1.
 */
object AcousticCaptionAligner {

    fun alignCuesToEnvelope(
        cues: List<SubtitleCue>,
        envelope: AudioEnergyEnvelope,
        speechThresholdDb: Float? = null,
        forceRealignExistingWords: Boolean = false
    ): List<SubtitleCue> {
        if (cues.isEmpty() || envelope.frameCount == 0) return cues

        val threshold = speechThresholdDb ?: estimateAdaptiveThresholdDb(envelope)
        val sorted = cues.sortedBy { it.startTimeMs }
        val aligned = ArrayList<SubtitleCue>(sorted.size)

        for (i in sorted.indices) {
            val cue = sorted[i]
            val rawTokens = cue.text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            if (rawTokens.isEmpty()) continue

            val hasExactWords = !forceRealignExistingWords &&
                !cue.words.isNullOrEmpty() &&
                cue.words.size == rawTokens.size
            if (hasExactWords) {
                aligned.add(cue)
                continue
            }

            val prevLimit = if (aligned.isNotEmpty()) aligned.last().endTimeMs else 0L
            val nextLimit = if (i < sorted.lastIndex) {
                sorted[i + 1].startTimeMs.coerceAtLeast(cue.endTimeMs)
            } else {
                maxOf(envelope.totalDurationMs, cue.endTimeMs)
            }

            val alignedCue = alignSingleCue(
                cue = cue,
                rawTokens = rawTokens,
                envelope = envelope,
                thresholdDb = threshold,
                minAllowedStartMs = prevLimit,
                maxAllowedEndMs = nextLimit
            )
            aligned.add(alignedCue)
        }

        // Guarantee strict non-overlapping sequential cues
        for (i in 0 until aligned.size - 1) {
            val cur = aligned[i]
            val next = aligned[i + 1]
            if (cur.endTimeMs > next.startTimeMs) {
                val clampedEnd = next.startTimeMs.coerceAtLeast(cur.startTimeMs + 40L)
                val clampedWords = cur.words?.map { w ->
                    val ws = w.startTimeMs.coerceAtMost(clampedEnd - 20L).coerceAtLeast(cur.startTimeMs)
                    val we = w.endTimeMs.coerceIn(ws + 20L, clampedEnd)
                    w.copy(startTimeMs = ws, endTimeMs = we)
                }
                aligned[i] = cur.copy(endTimeMs = clampedEnd, words = clampedWords)
            }
        }
        return aligned
    }

    internal fun estimateAdaptiveThresholdDb(envelope: AudioEnergyEnvelope): Float {
        if (envelope.frameCount == 0) return -36f
        val sampleStep = (envelope.frameCount / 400).coerceAtLeast(1)
        val samples = ArrayList<Float>((envelope.frameCount / sampleStep) + 1)
        var idx = 0
        while (idx < envelope.frameCount) {
            samples.add(envelope.rmsDbFrames[idx])
            idx += sampleStep
        }
        samples.sort()
        val floor = samples[(samples.size * 0.20).toInt().coerceIn(0, samples.lastIndex)]
        val peak = samples[(samples.size * 0.90).toInt().coerceIn(0, samples.lastIndex)]
        val mid = floor + ((peak - floor) * 0.28f)
        return mid.coerceIn(-44f, -24f)
    }

    private fun alignSingleCue(
        cue: SubtitleCue,
        rawTokens: List<String>,
        envelope: AudioEnergyEnvelope,
        thresholdDb: Float,
        minAllowedStartMs: Long,
        maxAllowedEndMs: Long
    ): SubtitleCue {
        val frameMs = envelope.frameDurationMs.coerceAtLeast(1)
        // Search slightly before/after the rough cue bounds to recover speech onset/offset drift
        val searchStartMs = (cue.startTimeMs - 280L).coerceAtLeast(minAllowedStartMs)
        val searchEndMs = (cue.endTimeMs + 280L).coerceAtMost(maxAllowedEndMs)

        val firstSpeechMs = findFirstSpeechFrameMs(envelope, searchStartMs, cue.endTimeMs, thresholdDb)
            ?: cue.startTimeMs
        val lastSpeechMs = findLastSpeechFrameMs(envelope, cue.startTimeMs, searchEndMs, thresholdDb)
            ?: cue.endTimeMs

        // Trim silent lead-in & trailing silence while respecting neighbor limits
        val cueStart = firstSpeechMs.coerceIn(minAllowedStartMs, maxOf(minAllowedStartMs, cue.endTimeMs - 80L))
        val cueEnd = (lastSpeechMs + frameMs).coerceIn(cueStart + 80L, maxOf(cueStart + 80L, maxAllowedEndMs))

        // Build list of active speech intervals inside [cueStart, cueEnd], skipping internal pauses >= 120ms
        val activeRanges = extractActiveSpeechRanges(
            envelope = envelope,
            startMs = cueStart,
            endMs = cueEnd,
            thresholdDb = thresholdDb,
            minPauseGapMs = 120L
        )
        val usableRanges = if (activeRanges.isNotEmpty() && activeRanges.sumOf { it.second - it.first } >= 60L) {
            activeRanges
        } else {
            listOf(cueStart to cueEnd)
        }

        val totalActiveMs = usableRanges.sumOf { (it.second - it.first).coerceAtLeast(1L) }.toDouble()
        val weights = rawTokens.map { syllableWeight(it) }
        val totalWeight = weights.sum().coerceAtLeast(1.0)

        fun mapActiveOffsetToMs(activeOffsetMs: Double): Long {
            var remaining = activeOffsetMs.coerceIn(0.0, totalActiveMs)
            for ((s, e) in usableRanges) {
                val len = (e - s).toDouble()
                if (remaining <= len) {
                    return (s + remaining).toLong().coerceIn(s, e)
                }
                remaining -= len
            }
            return usableRanges.last().second
        }

        // Compute ideal word boundaries in active-speech space, then snap to nearby RMS valleys
        val boundaryMs = LongArray(rawTokens.size + 1)
        boundaryMs[0] = usableRanges.first().first
        boundaryMs[rawTokens.size] = usableRanges.last().second

        var accWeight = 0.0
        for (i in 0 until rawTokens.lastIndex) {
            accWeight += weights[i]
            val idealMs = mapActiveOffsetToMs((accWeight / totalWeight) * totalActiveMs)
            val prevBound = boundaryMs[i] + 40L
            val nextLimit = (usableRanges.last().second - (rawTokens.lastIndex - i) * 40L).coerceAtLeast(prevBound)
            val snapped = snapToLocalEnergyValley(
                envelope = envelope,
                targetMs = idealMs,
                minMs = prevBound,
                maxMs = nextLimit,
                searchRadiusMs = 90L
            )
            boundaryMs[i + 1] = snapped.coerceIn(prevBound, nextLimit)
        }

        val words = ArrayList<SubtitleWord>(rawTokens.size)
        for (i in rawTokens.indices) {
            val rawS = boundaryMs[i]
            val rawE = boundaryMs[i + 1].coerceAtLeast(rawS + 40L)
            // Trim pure silence between words if boundary spanned an internal pause
            val wordS = findFirstSpeechFrameMs(envelope, rawS, rawE, thresholdDb)?.coerceIn(rawS, rawE - 30L) ?: rawS
            val wordE = rawE.coerceAtLeast(wordS + 40L)
            words.add(SubtitleWord(rawTokens[i], wordS, wordE))
        }

        val finalStart = words.first().startTimeMs
        val finalEnd = words.last().endTimeMs.coerceAtLeast(finalStart + 80L)
        return cue.copy(startTimeMs = finalStart, endTimeMs = finalEnd, words = words)
    }

    private fun syllableWeight(word: String): Double {
        val letters = word.lowercase().filter { it.isLetterOrDigit() }
        if (letters.isEmpty()) return 1.5
        var vowelGroups = 0
        var prevVowel = false
        for (ch in letters) {
            val isVowel = ch in "aeiouy"
            if (isVowel && !prevVowel) vowelGroups++
            prevVowel = isVowel
        }
        val syllables = vowelGroups.coerceAtLeast(1)
        return (letters.length * 0.55) + (syllables * 1.4)
    }

    private fun findFirstSpeechFrameMs(
        envelope: AudioEnergyEnvelope,
        startMs: Long,
        endMs: Long,
        thresholdDb: Float
    ): Long? {
        if (endMs <= startMs || envelope.frameCount == 0) return null
        val startIdx = envelope.indexForMs(startMs)
        val endIdx = envelope.indexForMs(endMs)
        for (idx in startIdx..endIdx) {
            if (envelope.rmsDbFrames[idx] >= thresholdDb) {
                return envelope.msForIndex(idx).coerceIn(startMs, endMs)
            }
        }
        return null
    }

    private fun findLastSpeechFrameMs(
        envelope: AudioEnergyEnvelope,
        startMs: Long,
        endMs: Long,
        thresholdDb: Float
    ): Long? {
        if (endMs <= startMs || envelope.frameCount == 0) return null
        val startIdx = envelope.indexForMs(startMs)
        val endIdx = envelope.indexForMs(endMs)
        for (idx in endIdx downTo startIdx) {
            if (envelope.rmsDbFrames[idx] >= thresholdDb) {
                return envelope.msForIndex(idx).coerceIn(startMs, endMs)
            }
        }
        return null
    }

    private fun extractActiveSpeechRanges(
        envelope: AudioEnergyEnvelope,
        startMs: Long,
        endMs: Long,
        thresholdDb: Float,
        minPauseGapMs: Long
    ): List<Pair<Long, Long>> {
        val frameMs = envelope.frameDurationMs.coerceAtLeast(1)
        val startIdx = envelope.indexForMs(startMs)
        val endIdx = envelope.indexForMs(endMs)
        val raw = mutableListOf<Pair<Long, Long>>()
        var segStart: Long? = null

        for (idx in startIdx..endIdx) {
            val active = envelope.rmsDbFrames[idx] >= thresholdDb
            val t = envelope.msForIndex(idx).coerceIn(startMs, endMs)
            if (active && segStart == null) {
                segStart = t
            } else if (!active && segStart != null) {
                raw.add(segStart to t.coerceAtLeast(segStart + frameMs))
                segStart = null
            }
        }
        if (segStart != null) {
            raw.add(segStart to endMs.coerceAtLeast(segStart + frameMs))
        }
        if (raw.isEmpty()) return emptyList()

        // Merge short dips (< minPauseGapMs) like plosives ('p', 't', 'k') so words aren't fragmented
        val merged = mutableListOf<Pair<Long, Long>>()
        var curS = raw[0].first
        var curE = raw[0].second
        for (i in 1 until raw.size) {
            val (ns, ne) = raw[i]
            if (ns - curE < minPauseGapMs) {
                curE = maxOf(curE, ne)
            } else {
                merged.add(curS to curE)
                curS = ns
                curE = ne
            }
        }
        merged.add(curS to curE)
        return merged
    }

    private fun snapToLocalEnergyValley(
        envelope: AudioEnergyEnvelope,
        targetMs: Long,
        minMs: Long,
        maxMs: Long,
        searchRadiusMs: Long
    ): Long {
        if (maxMs <= minMs || envelope.frameCount == 0) return targetMs.coerceIn(minMs, maxOf(minMs, maxMs))
        val lo = (targetMs - searchRadiusMs).coerceAtLeast(minMs)
        val hi = (targetMs + searchRadiusMs).coerceAtMost(maxMs)
        val loIdx = envelope.indexForMs(lo)
        val hiIdx = envelope.indexForMs(hi)

        var bestMs = targetMs.coerceIn(lo, hi)
        var bestScore = Float.MAX_VALUE
        for (idx in loIdx..hiIdx) {
            val t = envelope.msForIndex(idx).coerceIn(lo, hi)
            val distPenalty = (kotlin.math.abs(t - targetMs).toFloat() / searchRadiusMs.coerceAtLeast(1L)) * 3.0f
            val score = envelope.rmsDbFrames[idx] + distPenalty
            if (score < bestScore) {
                bestScore = score
                bestMs = t
            }
        }
        return bestMs
    }
}
