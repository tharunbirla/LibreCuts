package com.tharunbirla.librecuts.ai.compiler

import com.tharunbirla.librecuts.ai.dsp.AudioEnergyEnvelope
import com.tharunbirla.librecuts.ai.dsp.BoundarySnapper
import com.tharunbirla.librecuts.models.EditOperation
import com.tharunbirla.librecuts.models.TimeRange
import com.tharunbirla.librecuts.models.TranscriptDocument
import com.tharunbirla.librecuts.models.VideoProject

data class CompiledCutPlan(
    val keptSegments: List<TimeRange>,
    val cutSegments: List<TimeRange>,
    val originalDurationMs: Long,
    val editedDurationMs: Long,
    val timeMapper: TimelineTimeMapper
) {
    val totalRemovedMs: Long get() = (originalDurationMs - editedDurationMs).coerceAtLeast(0L)
}

/**
 * Compiles a Descript-style TranscriptDocument (deleted tokens) + optional DSP envelope
 * into LibreCuts' native non-destructive timeline operations (Trim + Merge of MergeItems),
 * and provides reverse sync when the user manually tweaks clip handles on the timeline.
 */
object TimelineCutCompiler {

    fun compileFromTranscript(
        document: TranscriptDocument,
        envelope: AudioEnergyEnvelope? = null,
        snapConfig: BoundarySnapper.SnapConfig = BoundarySnapper.SnapConfig(
            preSpeechPaddingMs = document.paddingMs,
            postSpeechPaddingMs = document.paddingMs,
            speechThresholdDb = document.silenceThresholdDb
        )
    ): CompiledCutPlan {
        val rawCuts = document.tokens
            .filter { it.isDeleted && it.sourceEndMs > it.sourceStartMs }
            .map { TimeRange(it.sourceStartMs, it.sourceEndMs) }

        return compileFromRawCuts(
            rawCuts = rawCuts,
            sourceDurationMs = document.sourceDurationMs,
            envelope = envelope,
            snapConfig = snapConfig
        )
    }

    fun compileFromRawCuts(
        rawCuts: List<TimeRange>,
        sourceDurationMs: Long,
        envelope: AudioEnergyEnvelope? = null,
        snapConfig: BoundarySnapper.SnapConfig = BoundarySnapper.SnapConfig()
    ): CompiledCutPlan {
        if (sourceDurationMs <= 0L) {
            return CompiledCutPlan(emptyList(), emptyList(), 0L, 0L, TimelineTimeMapper(emptyList()))
        }

        val refinedCuts = BoundarySnapper.refineCutIntervals(
            rawCuts = rawCuts,
            totalDurationMs = sourceDurationMs,
            envelope = envelope,
            config = snapConfig
        )

        val kept = invertCuts(refinedCuts, sourceDurationMs)
        val safeKept = if (kept.isEmpty()) listOf(TimeRange(0L, sourceDurationMs)) else kept
        val mapper = TimelineTimeMapper(safeKept)

        return CompiledCutPlan(
            keptSegments = safeKept,
            cutSegments = refinedCuts,
            originalDurationMs = sourceDurationMs,
            editedDurationMs = mapper.totalEditedDurationMs,
            timeMapper = mapper
        )
    }

    /**
     * Applies [plan] onto [project] non-destructively:
     * - Segment 0 becomes EditOperation.Trim(kept[0].startMs, kept[0].endMs)
     * - Segments 1..N become EditOperation.Merge(items) referencing project.sourceUri
     * Preserves global effects (Crop, CanvasBackground, EnhancedAudio, overlays, etc.).
     */
    fun applyCutPlanToProject(
        project: VideoProject,
        sourceDurationMs: Long,
        plan: CompiledCutPlan,
        updatedTranscript: TranscriptDocument? = project.transcript
    ): VideoProject {
        val kept = plan.keptSegments
            .map { seg ->
                val s = seg.startMs.coerceIn(0L, sourceDurationMs.coerceAtLeast(1L))
                val e = seg.endMs.coerceIn(s, sourceDurationMs.coerceAtLeast(s))
                TimeRange(s, e)
            }
            .filter { it.endMs > it.startMs + 20L }
        if (kept.isEmpty()) return project.copy(transcript = updatedTranscript)

        val existingOps = project.operations
        val speedMain = existingOps.filterIsInstance<EditOperation.SpeedMain>().lastOrNull()
        val reverseMain = existingOps.filterIsInstance<EditOperation.ReverseMain>().lastOrNull()
        val mirrorMain = existingOps.filterIsInstance<EditOperation.MirrorMain>().lastOrNull()
        val maskMain = existingOps.filterIsInstance<EditOperation.MaskMain>().lastOrNull()

        val speed = speedMain?.speed ?: 1.0f
        val isReversed = reverseMain?.isReversed ?: false
        val isMirrored = mirrorMain?.isMirrored ?: false
        val maskConfig = maskMain?.maskConfig ?: EditOperation.MaskConfig()
        val mainProxyUri = reverseMain?.proxyUri ?: speedMain?.proxyUri

        // Keep all non-segment-layout operations (Crop, Audio, Overlays, Subtitles, EnhancedAudio, CanvasBackground, etc.)
        val preservedOps = existingOps.filterNot {
            it is EditOperation.Trim ||
                it is EditOperation.Merge ||
                it is EditOperation.Transition
        }.toMutableList()

        val firstSeg = kept.first()
        val isFullUnedited = kept.size == 1 && firstSeg.startMs == 0L && firstSeg.endMs >= sourceDurationMs
        if (!isFullUnedited) {
            preservedOps.add(0, EditOperation.Trim(firstSeg.startMs, firstSeg.endMs))
        }

        if (kept.size > 1) {
            val mergeItems = kept.drop(1).map { seg ->
                EditOperation.MergeItem(
                    uri = project.sourceUri,
                    durationMs = sourceDurationMs,
                    trimStartMs = seg.startMs,
                    trimEndMs = seg.endMs,
                    speed = speed,
                    proxyUri = mainProxyUri,
                    scrubProxyUri = project.scrubProxyUri,
                    isReversed = isReversed,
                    isMirrored = isMirrored,
                    maskConfig = maskConfig,
                    isImage = false
                )
            }
            preservedOps.add(EditOperation.Merge(mergeItems))
        }

        return project.copy(
            operations = preservedOps,
            transcript = updatedTranscript,
            lastModifiedAt = System.currentTimeMillis()
        )
    }

    /**
     * Extracts the current kept source-time segments for project.sourceUri from a VideoProject,
     * used for bidirectional Timeline -> Transcript synchronization and live word highlight mapping.
     */
    fun extractKeptSegmentsForSource(project: VideoProject, sourceDurationMs: Long): List<TimeRange> {
        val segments = mutableListOf<TimeRange>()
        val trimOp = project.operations.filterIsInstance<EditOperation.Trim>().lastOrNull()
        if (trimOp != null) {
            segments.add(TimeRange(trimOp.startMs, trimOp.endMs))
        } else if (sourceDurationMs > 0L) {
            segments.add(TimeRange(0L, sourceDurationMs))
        }

        val mergeOp = project.operations.filterIsInstance<EditOperation.Merge>().firstOrNull()
        if (mergeOp != null) {
            for (item in mergeOp.items) {
                if (item.uri == project.sourceUri && item.trimEndMs > item.trimStartMs) {
                    segments.add(TimeRange(item.trimStartMs, item.trimEndMs))
                }
            }
        }
        return segments
    }

    /**
     * Reverse-syncs manual timeline edits (e.g. dragging clip trim handles or deleting a segment)
     * back into [TranscriptDocument] so strikethroughs always match what's actually on the timeline.
     */
    fun syncTranscriptWithProject(
        document: TranscriptDocument,
        project: VideoProject
    ): TranscriptDocument {
        val kept = extractKeptSegmentsForSource(project, document.sourceDurationMs)
        if (kept.isEmpty()) return document

        val syncedTokens = document.tokens.map { token ->
            val mid = token.midpointMs
            val isInsideKept = kept.any { mid in it.startMs..it.endMs }
            if (token.isDeleted == !isInsideKept) token else token.copy(isDeleted = !isInsideKept)
        }
        return document.copy(tokens = syncedTokens)
    }

    private fun invertCuts(cuts: List<TimeRange>, totalDurationMs: Long): List<TimeRange> {
        if (cuts.isEmpty()) return listOf(TimeRange(0L, totalDurationMs))
        val kept = mutableListOf<TimeRange>()
        var cursor = 0L
        for (cut in cuts.sortedBy { it.startMs }) {
            val s = cut.startMs.coerceIn(0L, totalDurationMs)
            val e = cut.endMs.coerceIn(s, totalDurationMs)
            if (s > cursor) {
                kept.add(TimeRange(cursor, s))
            }
            if (e > cursor) cursor = e
        }
        if (cursor < totalDurationMs) {
            kept.add(TimeRange(cursor, totalDurationMs))
        }
        return kept
    }
}
