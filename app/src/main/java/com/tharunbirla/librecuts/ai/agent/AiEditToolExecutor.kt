package com.tharunbirla.librecuts.ai.agent

import android.content.Context
import android.net.Uri
import com.tharunbirla.librecuts.ai.compiler.CompiledCutPlan
import com.tharunbirla.librecuts.ai.compiler.TimelineCutCompiler
import com.tharunbirla.librecuts.ai.compiler.TimelineTimeMapper
import com.tharunbirla.librecuts.ai.dsp.AudioEnergyEnvelope
import com.tharunbirla.librecuts.ai.provider.AiEditProposal
import com.tharunbirla.librecuts.ai.provider.AiToolAction
import com.tharunbirla.librecuts.ai.provider.TokenIdRange
import com.tharunbirla.librecuts.models.TranscriptDocument
import com.tharunbirla.librecuts.models.TranscriptIssueTag
import com.tharunbirla.librecuts.models.TranscriptToken
import com.tharunbirla.librecuts.viewmodels.VideoEditingViewModel
import com.tharunbirla.librecuts.viewmodels.addTextOperation
import com.tharunbirla.librecuts.viewmodels.addTransitionOperation
import com.tharunbirla.librecuts.viewmodels.applyAiGeneratedSubtitles
import com.tharunbirla.librecuts.viewmodels.applyAiTranscriptCuts
import com.tharunbirla.librecuts.viewmodels.updateMainVideoSpeed
import java.io.File

data class HighlightSpan(
    val sourceStartMs: Long,
    val sourceEndMs: Long,
    val label: String
)

data class PreviewedProposal(
    val proposal: AiEditProposal,
    val previewTranscript: TranscriptDocument,
    val compiledPlan: CompiledCutPlan?,
    val affectedTokenIds: Set<String>,
    val highlights: List<HighlightSpan> = emptyList()
) {
    val hasActionableEdits: Boolean
        get() = proposal.actions.any { it !is AiToolAction.HighlightRanges }
}

/**
 * Translates structured Gemini tool-call proposals into previewable transcript diffs
 * and executes them cleanly through LibreCuts' native EditCommand / ViewModel APIs.
 */
object AiEditToolExecutor {

    /**
     * Computes a non-destructive preview of [proposal] on top of [currentTranscript]
     * without mutating the VideoProject yet.
     */
    fun buildPreview(
        proposal: AiEditProposal,
        currentTranscript: TranscriptDocument,
        envelope: AudioEnergyEnvelope? = null
    ): PreviewedProposal {
        var tokens = currentTranscript.tokens
        val affected = mutableSetOf<String>()
        val highlights = mutableListOf<HighlightSpan>()
        var hasCutMutation = false

        for (action in proposal.actions) {
            when (action) {
                is AiToolAction.DeleteTokenRanges -> {
                    val idxSet = resolveTokenIndices(tokens, action.ranges)
                    tokens = tokens.mapIndexed { idx, tok ->
                        if (idx in idxSet) {
                            affected.add(tok.id)
                            tok.copy(
                                isDeleted = true,
                                issueTag = if (tok.issueTag == TranscriptIssueTag.NONE) TranscriptIssueTag.AI_PROMPT_CUT else tok.issueTag,
                                issueReason = findReasonForIndex(tokens, action.ranges, idx) ?: tok.issueReason
                            )
                        } else tok
                    }
                    hasCutMutation = true
                }
                is AiToolAction.RestoreTokenRanges -> {
                    val idxSet = resolveTokenIndices(tokens, action.ranges)
                    tokens = tokens.mapIndexed { idx, tok ->
                        if (idx in idxSet) {
                            affected.add(tok.id)
                            tok.copy(isDeleted = false)
                        } else tok
                    }
                    hasCutMutation = true
                }
                is AiToolAction.KeepOnlyRanges -> {
                    val keepSet = resolveTokenIndices(tokens, action.ranges)
                    if (keepSet.isNotEmpty()) {
                        tokens = tokens.mapIndexed { idx, tok ->
                            val shouldDelete = idx !in keepSet
                            if (tok.isDeleted != shouldDelete) affected.add(tok.id)
                            tok.copy(
                                isDeleted = shouldDelete,
                                issueTag = if (shouldDelete && tok.issueTag == TranscriptIssueTag.NONE) {
                                    TranscriptIssueTag.AI_PROMPT_CUT
                                } else tok.issueTag,
                                issueReason = if (shouldDelete) (action.reason ?: "Trimmed for highlight") else tok.issueReason
                            )
                        }
                        hasCutMutation = true
                    }
                }
                is AiToolAction.HighlightRanges -> {
                    val idToIdx = tokens.withIndex().associate { it.value.id to it.index }
                    for (r in action.ranges) {
                        val sIdx = idToIdx[r.startTokenId] ?: continue
                        val eIdx = idToIdx[r.endTokenId] ?: sIdx
                        val lo = minOf(sIdx, eIdx)
                        val hi = maxOf(sIdx, eIdx)
                        highlights.add(
                            HighlightSpan(
                                sourceStartMs = tokens[lo].sourceStartMs,
                                sourceEndMs = tokens[hi].sourceEndMs,
                                label = r.reason?.takeIf { it.isNotBlank() } ?: "Highlight"
                            )
                        )
                    }
                }
                else -> Unit
            }
        }

        val updatedDoc = currentTranscript.copy(tokens = tokens)
        val compiled = if (hasCutMutation) {
            TimelineCutCompiler.compileFromTranscript(updatedDoc, envelope)
        } else {
            null
        }
        return PreviewedProposal(
            proposal = proposal,
            previewTranscript = updatedDoc,
            compiledPlan = compiled,
            affectedTokenIds = affected,
            highlights = highlights
        )
    }

    /**
     * Executes all actions in [preview] onto [viewModel] using native undoable commands.
     */
    fun applyPreviewedProposal(
        context: Context,
        viewModel: VideoEditingViewModel,
        preview: PreviewedProposal,
        envelope: AudioEnergyEnvelope? = null
    ): String {
        val doc = preview.previewTranscript
        var activePlan = preview.compiledPlan

        // 1. Apply cut mutations first so downstream captions/overlays align to the new timeline
        if (activePlan != null) {
            viewModel.applyAiTranscriptCuts(
                plan = activePlan,
                updatedTranscript = doc,
                sourceDurationMs = doc.sourceDurationMs,
                description = "AI Edit: ${preview.proposal.summary.take(36)}"
            )
        } else {
            // Compute mapper against current project cuts
            val currentProject = viewModel.project.value
            val kept = if (currentProject != null) {
                TimelineCutCompiler.extractKeptSegmentsForSource(currentProject, doc.sourceDurationMs)
            } else {
                emptyList()
            }
            activePlan = CompiledCutPlan(
                keptSegments = kept,
                cutSegments = emptyList(),
                originalDurationMs = doc.sourceDurationMs,
                editedDurationMs = kept.sumOf { it.durationMs },
                timeMapper = TimelineTimeMapper(kept)
            )
        }

        val mapper = activePlan.timeMapper
        val appliedNotes = mutableListOf<String>()
        if (preview.compiledPlan != null) {
            val savedSec = preview.compiledPlan.totalRemovedMs / 1000.0
            appliedNotes.add(String.format(java.util.Locale.US, "Updated timeline (-%.1fs)", savedSec))
        }

        // 2. Apply non-cut tool actions (captions, text overlays, speed, transitions)
        for (action in preview.proposal.actions) {
            when (action) {
                is AiToolAction.GenerateCaptions -> {
                    val count = generateAndApplyCaptions(
                        context = context,
                        viewModel = viewModel,
                        transcript = doc,
                        timeMapper = mapper,
                        fontSize = action.fontSize,
                        colorHex = action.colorHex,
                        backgroundColorHex = action.backgroundColorHex,
                        positionLabel = action.positionLabel
                    )
                    appliedNotes.add("Generated $count caption cues")
                }
                is AiToolAction.AddTextOverlay -> {
                    val startTok = doc.tokens.find { it.id == action.startTokenId }
                    val endTok = doc.tokens.find { it.id == action.endTokenId } ?: startTok
                    val tlStart = startTok?.let { mapper.sourceToNearestTimeline(it.sourceStartMs) } ?: 0L
                    val tlEnd = endTok?.let { mapper.sourceToNearestTimeline(it.sourceEndMs) }
                        ?.coerceAtLeast(tlStart + 1500L) ?: (tlStart + 3000L)
                    viewModel.addTextOperation(
                        text = action.text,
                        fontSize = action.fontSize,
                        position = action.positionLabel,
                        color = action.colorHex,
                        startTimeMs = tlStart,
                        endTimeMs = tlEnd
                    )
                    appliedNotes.add("Added text \"${action.text}\"")
                }
                is AiToolAction.SetSpeed -> {
                    viewModel.updateMainVideoSpeed(action.speed, proxyUri = null)
                    appliedNotes.add("Set speed ${action.speed}x")
                }
                is AiToolAction.AddTransitions -> {
                    val mergeOp = viewModel.project.value?.operations
                        ?.filterIsInstance<com.tharunbirla.librecuts.models.EditOperation.Merge>()
                        ?.firstOrNull()
                    val gapCount = mergeOp?.items?.size ?: 0
                    for (gapIdx in 0 until gapCount) {
                        viewModel.addTransitionOperation(gapIdx, action.transitionType, action.durationMs)
                    }
                    if (gapCount > 0) {
                        appliedNotes.add("Added ${action.transitionType} transitions")
                    }
                }
                else -> Unit
            }
        }

        return appliedNotes.joinToString(" • ").ifBlank { "AI edit applied" }
    }

    /**
     * Generates post-cut synced SRT captions from [transcript] and attaches them via
     * LibreCuts' native `EditOperation.AddSubtitles`.
     */
    fun generateAndApplyCaptions(
        context: Context,
        viewModel: VideoEditingViewModel,
        transcript: TranscriptDocument,
        timeMapper: TimelineTimeMapper,
        fontSize: Int = 22,
        colorHex: String = "#FFFFFF",
        backgroundColorHex: String = "#99000000",
        positionLabel: String = "Bottom Center"
    ): Int {
        val cues = timeMapper.remapSubtitles(transcript.tokens)
        if (cues.isEmpty()) return 0

        val srtContent = TimelineTimeMapper.formatSrt(cues)
        val srtDir = File(context.filesDir, "ai_subtitles").apply { mkdirs() }
        val srtFile = File(srtDir, "ai_captions_${System.currentTimeMillis()}.srt")
        srtFile.writeText(srtContent)

        viewModel.applyAiGeneratedSubtitles(
            subtitlesUri = Uri.fromFile(srtFile),
            srtContent = srtContent,
            cues = cues,
            fileName = srtFile.name,
            color = colorHex,
            backgroundColor = backgroundColorHex,
            fontSize = fontSize,
            position = com.tharunbirla.librecuts.models.TextPosition.fromLabel(positionLabel)
        )
        return cues.size
    }

    internal fun resolveTokenIndices(
        tokens: List<TranscriptToken>,
        ranges: List<TokenIdRange>
    ): Set<Int> {
        if (tokens.isEmpty() || ranges.isEmpty()) return emptySet()
        val idToIndex = tokens.withIndex().associate { it.value.id to it.index }
        val indices = mutableSetOf<Int>()
        for (range in ranges) {
            val startIdx = idToIndex[range.startTokenId] ?: continue
            val endIdx = idToIndex[range.endTokenId] ?: startIdx
            val lo = minOf(startIdx, endIdx)
            val hi = maxOf(startIdx, endIdx)
            for (i in lo..hi) indices.add(i)
        }
        return indices
    }

    private fun findReasonForIndex(
        tokens: List<TranscriptToken>,
        ranges: List<TokenIdRange>,
        index: Int
    ): String? {
        val idToIndex = tokens.withIndex().associate { it.value.id to it.index }
        for (range in ranges) {
            val s = idToIndex[range.startTokenId] ?: continue
            val e = idToIndex[range.endTokenId] ?: s
            if (index in minOf(s, e)..maxOf(s, e) && !range.reason.isNullOrBlank()) {
                return range.reason
            }
        }
        return null
    }
}
