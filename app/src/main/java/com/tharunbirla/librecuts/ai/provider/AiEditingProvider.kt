package com.tharunbirla.librecuts.ai.provider

import com.tharunbirla.librecuts.ai.audio.PreparedAudioChunk
import com.tharunbirla.librecuts.models.TranscriptDocument
import com.tharunbirla.librecuts.models.TranscriptIssueTag
import com.tharunbirla.librecuts.models.TranscriptToken

data class AiIssueAnnotation(
    val startMs: Long,
    val endMs: Long,
    val category: TranscriptIssueTag,
    val reason: String
)

data class ChunkAnalysisResult(
    val words: List<TranscriptToken>,
    val issues: List<AiIssueAnnotation>
)

data class TokenIdRange(
    val startTokenId: String,
    val endTokenId: String,
    val reason: String? = null
)

/**
 * Typed tool actions returned by the AI editing agent.
 * Every action is previewed to the user before being executed via LibreCuts' EditCommand system.
 */
sealed class AiToolAction {
    data class DeleteTokenRanges(val ranges: List<TokenIdRange>) : AiToolAction()
    data class RestoreTokenRanges(val ranges: List<TokenIdRange>) : AiToolAction()
    data class KeepOnlyRanges(val ranges: List<TokenIdRange>, val reason: String? = null) : AiToolAction()
    data class HighlightRanges(val ranges: List<TokenIdRange>) : AiToolAction()
    data class GenerateCaptions(
        val fontSize: Int = 22,
        val colorHex: String = "#FFFFFF",
        val backgroundColorHex: String = "#99000000",
        val positionLabel: String = "Bottom Center"
    ) : AiToolAction()
    data class AddTextOverlay(
        val text: String,
        val startTokenId: String,
        val endTokenId: String,
        val positionLabel: String = "Center Top",
        val colorHex: String = "#FFFFFF",
        val fontSize: Int = 32
    ) : AiToolAction()
    data class SetSpeed(val speed: Float) : AiToolAction()
    data class AddTransitions(val transitionType: String, val durationMs: Long = 350L) : AiToolAction()
}

data class AiEditProposal(
    val summary: String,
    val actions: List<AiToolAction>
)

/**
 * Pluggable AI editing provider interface (implemented by GeminiAiClient; extensible to OpenAI/local servers).
 */
interface AiEditingProvider {
    suspend fun testConnection(): Result<String>

    suspend fun analyzeAudioChunk(
        chunk: PreparedAudioChunk,
        chunkIndex: Int,
        totalChunks: Int
    ): Result<ChunkAnalysisResult>

    suspend fun generateCaptionsForChunk(
        chunk: PreparedAudioChunk
    ): Result<List<com.tharunbirla.librecuts.models.SubtitleCue>>

    suspend fun planPromptEdits(
        userPrompt: String,
        transcript: TranscriptDocument,
        currentEditedDurationMs: Long
    ): Result<AiEditProposal>
}
