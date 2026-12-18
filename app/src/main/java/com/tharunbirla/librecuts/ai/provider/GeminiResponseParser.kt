package com.tharunbirla.librecuts.ai.provider

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.tharunbirla.librecuts.models.TimeRange
import com.tharunbirla.librecuts.models.TranscriptIssueTag
import com.tharunbirla.librecuts.models.TranscriptToken
import com.tharunbirla.librecuts.models.TranscriptTokenKind
import java.util.Locale

/**
 * Pure-Kotlin JSON parser and transcript merger for Gemini structured outputs and tool calls.
 */
object GeminiResponseParser {

    private val COMMON_FILLERS = setOf(
        "um", "uh", "uhm", "umm", "er", "erm", "ah", "ahh", "hmm", "hm", "mm"
    )

    /**
     * Parses Gemini's `generateContent` JSON payload for an audio chunk analysis pass.
     * Offsets all local chunk timestamps by [chunkOffsetMs] into source video time.
     */
    fun parseChunkAnalysisResponse(
        responseBody: String,
        chunkOffsetMs: Long,
        chunkDurationMs: Long,
        chunkIndex: Int
    ): Result<ChunkAnalysisResult> {
        return try {
            val root = JsonParser.parseString(responseBody).asJsonObject
            val textPayload = extractFirstCandidateText(root)
                ?: return Result.failure(IllegalStateException("Gemini returned an empty response for chunk $chunkIndex"))

            val cleanedJson = stripMarkdownCodeFences(textPayload)
            val data = JsonParser.parseString(cleanedJson).asJsonObject

            val issues = mutableListOf<AiIssueAnnotation>()
            val issuesArr = data.getAsJsonArray("issues")
            if (issuesArr != null) {
                for (el in issuesArr) {
                    if (!el.isJsonObject) continue
                    val obj = el.asJsonObject
                    val rawStart = obj.get("start_ms")?.asLong ?: continue
                    val rawEnd = obj.get("end_ms")?.asLong ?: continue
                    val clampedStart = rawStart.coerceIn(0L, chunkDurationMs)
                    val clampedEnd = rawEnd.coerceIn(clampedStart, chunkDurationMs)
                    if (clampedEnd <= clampedStart) continue

                    val catStr = obj.get("category")?.asString?.uppercase(Locale.US).orEmpty()
                    val tag = when {
                        catStr.contains("FILLER") -> TranscriptIssueTag.FILLER
                        catStr.contains("FALSE") -> TranscriptIssueTag.FALSE_START
                        catStr.contains("REPEAT") || catStr.contains("RETAKE") -> TranscriptIssueTag.REPEATED_TAKE
                        catStr.contains("SILENCE") -> TranscriptIssueTag.SILENCE
                        else -> TranscriptIssueTag.FALSE_START
                    }
                    val reason = obj.get("reason")?.asString?.takeIf { it.isNotBlank() } ?: tag.name.lowercase(Locale.US)
                    issues.add(
                        AiIssueAnnotation(
                            startMs = chunkOffsetMs + clampedStart,
                            endMs = chunkOffsetMs + clampedEnd,
                            category = tag,
                            reason = reason
                        )
                    )
                }
            }

            val words = mutableListOf<TranscriptToken>()
            val tokensArr = data.getAsJsonArray("words") ?: data.getAsJsonArray("tokens")
            if (tokensArr != null) {
                for ((i, el) in tokensArr.withIndex()) {
                    if (!el.isJsonObject) continue
                    val obj = el.asJsonObject
                    val wordText = obj.get("text")?.asString?.trim().orEmpty()
                    if (wordText.isEmpty()) continue
                    val rawStart = obj.get("start_ms")?.asLong ?: continue
                    val rawEnd = (obj.get("end_ms")?.asLong ?: (rawStart + 250L))
                    val localStart = rawStart.coerceIn(0L, chunkDurationMs)
                    val localEnd = rawEnd.coerceIn(localStart + 20L, chunkDurationMs.coerceAtLeast(localStart + 20L))

                    val srcStart = chunkOffsetMs + localStart
                    val srcEnd = chunkOffsetMs + localEnd
                    val normalized = wordText.lowercase(Locale.US).replace(Regex("[^a-z']"), "")
                    val isFillerFlag = (obj.get("is_filler")?.asBoolean == true) || normalized in COMMON_FILLERS

                    // Check if any editorial issue covers this word's midpoint
                    val mid = (srcStart + srcEnd) / 2L
                    val matchingIssue = issues.firstOrNull { mid in it.startMs..it.endMs }

                    val kind = if (isFillerFlag || matchingIssue?.category == TranscriptIssueTag.FILLER) {
                        TranscriptTokenKind.FILLER
                    } else {
                        TranscriptTokenKind.WORD
                    }
                    val issueTag = when {
                        matchingIssue != null -> matchingIssue.category
                        kind == TranscriptTokenKind.FILLER -> TranscriptIssueTag.FILLER
                        else -> TranscriptIssueTag.NONE
                    }

                    words.add(
                        TranscriptToken(
                            id = "c${chunkIndex}_w$i",
                            text = wordText,
                            sourceStartMs = srcStart,
                            sourceEndMs = srcEnd,
                            kind = kind,
                            issueTag = issueTag,
                            issueReason = matchingIssue?.reason ?: if (kind == TranscriptTokenKind.FILLER) "Filler word" else null,
                            isDeleted = false
                        )
                    )
                }
            }

            Result.success(ChunkAnalysisResult(words = words, issues = issues))
        } catch (e: Exception) {
            Result.failure(IllegalStateException("Failed to parse Gemini audio analysis JSON: ${e.message}", e))
        }
    }

    /**
     * Parses phrase-level fast caption JSON (`{ cues: [{ start_ms, end_ms, text }] }`).
     */
    fun parseFastCaptionResponse(
        responseBody: String,
        chunkOffsetMs: Long,
        chunkDurationMs: Long
    ): Result<List<com.tharunbirla.librecuts.models.SubtitleCue>> {
        return try {
            val root = JsonParser.parseString(responseBody).asJsonObject
            val textPayload = extractFirstCandidateText(root)
                ?: return Result.failure(IllegalStateException("Gemini returned empty captions response"))
            val data = JsonParser.parseString(stripMarkdownCodeFences(textPayload)).asJsonObject
            val cuesArr = data.getAsJsonArray("cues") ?: return Result.success(emptyList())

            val result = mutableListOf<com.tharunbirla.librecuts.models.SubtitleCue>()
            for (el in cuesArr) {
                if (!el.isJsonObject) continue
                val obj = el.asJsonObject
                val text = obj.get("text")?.asString?.trim().orEmpty()
                if (text.isEmpty()) continue
                val s = (obj.get("start_ms")?.asLong ?: continue).coerceIn(0L, chunkDurationMs)
                val e = (obj.get("end_ms")?.asLong ?: (s + 1200L)).coerceIn(s + 150L, chunkDurationMs.coerceAtLeast(s + 150L))
                result.add(
                    com.tharunbirla.librecuts.models.SubtitleCue(
                        startTimeMs = chunkOffsetMs + s,
                        endTimeMs = chunkOffsetMs + e,
                        text = text
                    )
                )
            }
            Result.success(result.sortedBy { it.startTimeMs })
        } catch (e: Exception) {
            Result.failure(IllegalStateException("Failed to parse captions JSON: ${e.message}", e))
        }
    }

    /**
     * Parses native `gemini-transcribe-1` word-level timing metadata (`audioTranscriptionMetadata.wordInfo[]`)
     * into CapCut-ready SubtitleCues with exact per-word SubtitleWord offsets.
     */
    fun parseGeminiTranscribe1Response(
        responseBody: String,
        chunkOffsetMs: Long
    ): Result<List<com.tharunbirla.librecuts.models.SubtitleCue>> {
        return try {
            val root = JsonParser.parseString(responseBody).asJsonObject
            val candidates = root.getAsJsonArray("candidates")
            val words = mutableListOf<com.tharunbirla.librecuts.models.SubtitleWord>()

            // Format A: candidates[0].audioTranscriptionMetadata.wordInfo[]
            val firstCand = candidates?.takeIf { it.size() > 0 }?.get(0)?.asJsonObject
            val metaObj = firstCand?.getAsJsonObject("audioTranscriptionMetadata")
                ?: root.getAsJsonObject("audioTranscriptionMetadata")
            val wordInfoArr = metaObj?.getAsJsonArray("wordInfo")
                ?: metaObj?.getAsJsonArray("words")
                ?: root.getAsJsonArray("words")

            if (wordInfoArr != null && wordInfoArr.size() > 0) {
                for (el in wordInfoArr) {
                    if (!el.isJsonObject) continue
                    val obj = el.asJsonObject
                    val wordText = (obj.get("word") ?: obj.get("text"))?.asString?.trim().orEmpty()
                    if (wordText.isEmpty()) continue
                    val startLocal = parseOffsetToMs(obj.get("startOffset") ?: obj.get("start_offset") ?: obj.get("start"))
                        ?: continue
                    val endLocal = parseOffsetToMs(obj.get("endOffset") ?: obj.get("end_offset") ?: obj.get("end"))
                        ?: (startLocal + 180L)
                    val s = chunkOffsetMs + startLocal.coerceAtLeast(0L)
                    val e = (chunkOffsetMs + endLocal).coerceAtLeast(s + 40L)
                    words.add(com.tharunbirla.librecuts.models.SubtitleWord(wordText, s, e))
                }
            }

            if (words.isNotEmpty()) {
                return Result.success(UniversalProviderParsers.groupWordsIntoCaptionCues(words))
            }

            // Format B: some transcribe responses place JSON inside candidate text
            val textPayload = extractFirstCandidateText(root).orEmpty().trim()
            if (textPayload.startsWith("{") || textPayload.startsWith("[") || textPayload.startsWith("```")) {
                val cleaned = stripMarkdownCodeFences(textPayload)
                if (cleaned.startsWith("{")) {
                    val parsedObj = JsonParser.parseString(cleaned).asJsonObject
                    val innerWords = parsedObj.getAsJsonArray("words") ?: parsedObj.getAsJsonArray("wordInfo")
                    if (innerWords != null && innerWords.size() > 0) {
                        for (el in innerWords) {
                            if (!el.isJsonObject) continue
                            val obj = el.asJsonObject
                            val wordText = (obj.get("word") ?: obj.get("text"))?.asString?.trim().orEmpty()
                            if (wordText.isEmpty()) continue
                            val startLocal = parseOffsetToMs(obj.get("start_ms") ?: obj.get("startOffset") ?: obj.get("start"))
                                ?: continue
                            val endLocal = parseOffsetToMs(obj.get("end_ms") ?: obj.get("endOffset") ?: obj.get("end"))
                                ?: (startLocal + 180L)
                            val s = chunkOffsetMs + startLocal.coerceAtLeast(0L)
                            val e = (chunkOffsetMs + endLocal).coerceAtLeast(s + 40L)
                            words.add(com.tharunbirla.librecuts.models.SubtitleWord(wordText, s, e))
                        }
                        if (words.isNotEmpty()) {
                            return Result.success(UniversalProviderParsers.groupWordsIntoCaptionCues(words))
                        }
                    }
                }
            }

            Result.failure(IllegalStateException("Gemini Transcribe did not return word-level timestamps"))
        } catch (e: Exception) {
            Result.failure(IllegalStateException("Failed to parse Gemini Transcribe response: ${e.message}", e))
        }
    }

    /**
     * Parses Google duration strings ("0.450s", "450ms", "1.2s") or numeric seconds/ms into milliseconds.
     */
    internal fun parseOffsetToMs(element: com.google.gson.JsonElement?): Long? {
        if (element == null || element.isJsonNull) return null
        if (element.isJsonPrimitive) {
            val prim = element.asJsonPrimitive
            if (prim.isNumber) {
                val v = prim.asDouble
                // Values <= 36000 are seconds unless clearly ms; standard Google durations use strings
                return if (v < 10_000.0 && v % 1.0 != 0.0) (v * 1000.0).toLong() else v.toLong()
            }
            if (prim.isString) {
                val raw = prim.asString.trim().lowercase()
                return when {
                    raw.endsWith("ms") -> raw.removeSuffix("ms").trim().toDoubleOrNull()?.toLong()
                    raw.endsWith("s") -> raw.removeSuffix("s").trim().toDoubleOrNull()?.let { (it * 1000.0).toLong() }
                    else -> raw.toDoubleOrNull()?.let { (it * 1000.0).toLong() }
                }
            }
        }
        return null
    }

    /**
     * Parses `GET /v1beta/models` into clean selectable model IDs (stripping the `models/` prefix).
     */
    fun parseGeminiModelsList(responseBody: String): List<String> {
        return try {
            val root = JsonParser.parseString(responseBody).asJsonObject
            val arr = root.getAsJsonArray("models") ?: return emptyList()
            val models = mutableListOf<String>()
            for (el in arr) {
                if (!el.isJsonObject) continue
                val obj = el.asJsonObject
                val name = obj.get("name")?.asString?.removePrefix("models/")?.trim().orEmpty()
                if (name.isEmpty()) continue
                val methods = obj.getAsJsonArray("supportedGenerationMethods")
                val supportsGenerate = methods == null || methods.any {
                    it.isJsonPrimitive && it.asString.contains("generate", ignoreCase = true)
                }
                if (supportsGenerate && (name.contains("gemini", ignoreCase = true) || name.contains("transcribe", ignoreCase = true))) {
                    models.add(name)
                }
            }
            models.distinct().sortedDescending()
        } catch (_: Exception) {
            emptyList()
        }
    }

    /**
     * Parses Gemini's tool-calling / functionCall response for natural-language prompt edits.
     */
    fun parsePromptEditResponse(responseBody: String): Result<AiEditProposal> {
        return try {
            val root = JsonParser.parseString(responseBody).asJsonObject
            val candidates = root.getAsJsonArray("candidates")
                ?: return Result.failure(IllegalStateException("No candidates in Gemini response"))
            if (candidates.size() == 0) {
                return Result.failure(IllegalStateException("Empty candidates list from Gemini"))
            }

            val parts = candidates[0].asJsonObject
                .getAsJsonObject("content")
                ?.getAsJsonArray("parts")
                ?: return Result.failure(IllegalStateException("No content parts in Gemini response"))

            val textParts = mutableListOf<String>()
            val actions = mutableListOf<AiToolAction>()

            for (partEl in parts) {
                if (!partEl.isJsonObject) continue
                val part = partEl.asJsonObject
                part.get("text")?.asString?.takeIf { it.isNotBlank() }?.let { textParts.add(it.trim()) }

                val fnCall = part.getAsJsonObject("functionCall") ?: continue
                val fnName = fnCall.get("name")?.asString.orEmpty()
                val args = fnCall.getAsJsonObject("args") ?: JsonObject()
                parseToolCall(fnName, args)?.let { actions.add(it) }
            }

            // Fallback: if model returned JSON text instead of native functionCall, try parsing summary
            val summary = textParts.joinToString("\n").ifBlank {
                if (actions.isNotEmpty()) buildAutoSummary(actions)
                else "No edits proposed."
            }

            Result.success(AiEditProposal(summary = summary, actions = actions))
        } catch (e: Exception) {
            Result.failure(IllegalStateException("Failed to parse Gemini edit proposal: ${e.message}", e))
        }
    }

    private fun parseToolCall(name: String, args: JsonObject): AiToolAction? {
        return when (name) {
            "delete_token_ranges" -> {
                val ranges = parseTokenRanges(args)
                if (ranges.isNotEmpty()) AiToolAction.DeleteTokenRanges(ranges) else null
            }
            "restore_token_ranges" -> {
                val ranges = parseTokenRanges(args)
                if (ranges.isNotEmpty()) AiToolAction.RestoreTokenRanges(ranges) else null
            }
            "keep_only_ranges" -> {
                val ranges = parseTokenRanges(args)
                val reason = args.get("reason")?.asString
                if (ranges.isNotEmpty()) AiToolAction.KeepOnlyRanges(ranges, reason) else null
            }
            "highlight_token_ranges" -> {
                val ranges = parseTokenRanges(args)
                if (ranges.isNotEmpty()) AiToolAction.HighlightRanges(ranges) else null
            }
            "generate_captions" -> {
                AiToolAction.GenerateCaptions(
                    fontSize = args.get("font_size")?.asInt?.coerceIn(14, 48) ?: 22,
                    colorHex = args.get("color_hex")?.asString?.takeIf { it.startsWith("#") } ?: "#FFFFFF",
                    backgroundColorHex = args.get("background_color_hex")?.asString ?: "#99000000",
                    positionLabel = args.get("position")?.asString ?: "Bottom Center"
                )
            }
            "add_text_overlay" -> {
                val text = args.get("text")?.asString?.trim().orEmpty()
                val startId = args.get("start_token_id")?.asString.orEmpty()
                val endId = args.get("end_token_id")?.asString ?: startId
                if (text.isNotEmpty() && startId.isNotEmpty()) {
                    AiToolAction.AddTextOverlay(
                        text = text,
                        startTokenId = startId,
                        endTokenId = endId,
                        positionLabel = args.get("position")?.asString ?: "Center Top",
                        colorHex = args.get("color_hex")?.asString?.takeIf { it.startsWith("#") } ?: "#FFFFFF",
                        fontSize = args.get("font_size")?.asInt?.coerceIn(16, 72) ?: 32
                    )
                } else null
            }
            "set_speed" -> {
                val speed = args.get("speed")?.asFloat?.coerceIn(0.25f, 4.0f) ?: return null
                AiToolAction.SetSpeed(speed)
            }
            "add_transitions" -> {
                val type = args.get("transition_type")?.asString?.lowercase(Locale.US) ?: "fade"
                val dur = args.get("duration_ms")?.asLong?.coerceIn(150L, 1500L) ?: 350L
                AiToolAction.AddTransitions(type, dur)
            }
            else -> null
        }
    }

    private fun parseTokenRanges(args: JsonObject): List<TokenIdRange> {
        val arr = args.getAsJsonArray("ranges") ?: return emptyList()
        val result = mutableListOf<TokenIdRange>()
        for (el in arr) {
            if (!el.isJsonObject) continue
            val obj = el.asJsonObject
            val startId = obj.get("start_token_id")?.asString?.trim().orEmpty()
            val endId = obj.get("end_token_id")?.asString?.trim()?.ifEmpty { startId } ?: startId
            if (startId.isNotEmpty()) {
                result.add(TokenIdRange(startId, endId, obj.get("reason")?.asString))
            }
        }
        return result
    }

    /**
     * Interleaves deterministic DSP [silenceIntervals] with AI-transcribed [words] in chronological
     * order so the Transcript Editor renders clickable silence pills (e.g. `[1.4s pause]`) inline
     * alongside spoken words, fillers, and false starts.
     */
    fun mergeWordsAndSilences(
        words: List<TranscriptToken>,
        silenceIntervals: List<TimeRange>
    ): List<TranscriptToken> {
        val combined = mutableListOf<TranscriptToken>()
        combined.addAll(words)

        for ((idx, silence) in silenceIntervals.withIndex()) {
            if (silence.durationMs < 200L) continue
            // Only insert silence pill if it doesn't heavily overlap a spoken word
            val overlapsSpeech = words.any { w ->
                val overlapStart = maxOf(w.sourceStartMs, silence.startMs)
                val overlapEnd = minOf(w.sourceEndMs, silence.endMs)
                (overlapEnd - overlapStart) > (w.durationMs * 0.6)
            }
            if (!overlapsSpeech) {
                val secLabel = String.format(Locale.US, "[%.1fs]", silence.durationMs / 1000.0)
                combined.add(
                    TranscriptToken(
                        id = "sil_$idx",
                        text = secLabel,
                        sourceStartMs = silence.startMs,
                        sourceEndMs = silence.endMs,
                        kind = TranscriptTokenKind.SILENCE,
                        issueTag = TranscriptIssueTag.SILENCE,
                        issueReason = "Silence (${silence.durationMs}ms)",
                        isDeleted = false
                    )
                )
            }
        }

        return combined.sortedBy { it.sourceStartMs }
    }

    /**
     * Builds an offline-only silence + speech-block transcript when no Gemini API key is configured.
     */
    fun buildOfflineSilenceTranscript(
        silenceIntervals: List<TimeRange>,
        speechIslands: List<TimeRange>
    ): List<TranscriptToken> {
        val tokens = mutableListOf<TranscriptToken>()
        speechIslands.forEachIndexed { idx, island ->
            val durSec = String.format(Locale.US, "%.1fs", island.durationMs / 1000.0)
            tokens.add(
                TranscriptToken(
                    id = "sp_$idx",
                    text = "Speech #${idx + 1} ($durSec)",
                    sourceStartMs = island.startMs,
                    sourceEndMs = island.endMs,
                    kind = TranscriptTokenKind.WORD,
                    issueTag = TranscriptIssueTag.NONE,
                    isDeleted = false
                )
            )
        }
        silenceIntervals.forEachIndexed { idx, sil ->
            val secLabel = String.format(Locale.US, "[%.1fs]", sil.durationMs / 1000.0)
            tokens.add(
                TranscriptToken(
                    id = "sil_$idx",
                    text = secLabel,
                    sourceStartMs = sil.startMs,
                    sourceEndMs = sil.endMs,
                    kind = TranscriptTokenKind.SILENCE,
                    issueTag = TranscriptIssueTag.SILENCE,
                    issueReason = "Silence (${sil.durationMs}ms)",
                    isDeleted = false
                )
            )
        }
        return tokens.sortedBy { it.sourceStartMs }
    }

    private fun extractFirstCandidateText(root: JsonObject): String? {
        val candidates = root.getAsJsonArray("candidates") ?: return null
        if (candidates.size() == 0) return null
        val parts = candidates[0].asJsonObject
            .getAsJsonObject("content")
            ?.getAsJsonArray("parts")
            ?: return null
        for (p in parts) {
            if (p.isJsonObject && p.asJsonObject.has("text")) {
                return p.asJsonObject.get("text").asString
            }
        }
        return null
    }

    private fun stripMarkdownCodeFences(raw: String): String {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("```")) return trimmed
        val firstNewline = trimmed.indexOf('\n')
        if (firstNewline == -1) return trimmed
        val endFence = trimmed.lastIndexOf("```")
        return if (endFence > firstNewline) {
            trimmed.substring(firstNewline + 1, endFence).trim()
        } else {
            trimmed.substring(firstNewline + 1).trim()
        }
    }

    private fun buildAutoSummary(actions: List<AiToolAction>): String {
        val parts = actions.map { action ->
            when (action) {
                is AiToolAction.DeleteTokenRanges -> "Cut ${action.ranges.size} section(s)"
                is AiToolAction.RestoreTokenRanges -> "Restore ${action.ranges.size} section(s)"
                is AiToolAction.KeepOnlyRanges -> "Keep ${action.ranges.size} highlight(s)"
                is AiToolAction.HighlightRanges -> "Highlight ${action.ranges.size} moment(s) on timeline"
                is AiToolAction.GenerateCaptions -> "Generate synced captions"
                is AiToolAction.AddTextOverlay -> "Add text overlay \"${action.text}\""
                is AiToolAction.SetSpeed -> "Set playback speed to ${action.speed}x"
                is AiToolAction.AddTransitions -> "Add ${action.transitionType} transitions"
            }
        }
        return parts.joinToString(" + ")
    }
}
