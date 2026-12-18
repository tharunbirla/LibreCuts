package com.tharunbirla.librecuts.models

import android.net.Uri
import java.io.Serializable

/**
 * Closed millisecond interval [startMs, endMs] in source media time.
 */
data class TimeRange(
    val startMs: Long,
    val endMs: Long
) : Serializable {
    val durationMs: Long get() = (endMs - startMs).coerceAtLeast(0L)
}

enum class TranscriptTokenKind : Serializable {
    WORD,
    FILLER,
    SILENCE
}

enum class TranscriptIssueTag : Serializable {
    NONE,
    SILENCE,
    FILLER,
    FALSE_START,
    REPEATED_TAKE,
    AI_PROMPT_CUT
}

/**
 * Single word or silence span in a Descript-style transcript anchored to source video time.
 */
data class TranscriptToken(
    val id: String,
    val text: String,
    val sourceStartMs: Long,
    val sourceEndMs: Long,
    val kind: TranscriptTokenKind = TranscriptTokenKind.WORD,
    val issueTag: TranscriptIssueTag = TranscriptIssueTag.NONE,
    val issueReason: String? = null,
    val isDeleted: Boolean = false
) : Serializable {
    val durationMs: Long get() = (sourceEndMs - sourceStartMs).coerceAtLeast(0L)
    val midpointMs: Long get() = (sourceStartMs + sourceEndMs) / 2L
}

/**
 * Persisted transcript document attached to a VideoProject so reopening .lcprj retains
 * word-level editing and AI annotations.
 */
data class TranscriptDocument(
    val sourceUri: Uri,
    val sourceDurationMs: Long,
    val analyzedAtMs: Long = System.currentTimeMillis(),
    val tokens: List<TranscriptToken> = emptyList(),
    val silenceThresholdDb: Float = -35f,
    val minSilenceMs: Long = 400L,
    val paddingMs: Long = 70L,
    val hasAiAnalysis: Boolean = false
) : Serializable {
    fun countByTag(tag: TranscriptIssueTag): Int = tokens.count { it.issueTag == tag }

    fun activeTokens(): List<TranscriptToken> = tokens.filterNot { it.isDeleted }

    fun deletedTokens(): List<TranscriptToken> = tokens.filter { it.isDeleted }
}
