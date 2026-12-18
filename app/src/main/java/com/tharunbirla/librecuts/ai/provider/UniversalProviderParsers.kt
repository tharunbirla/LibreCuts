package com.tharunbirla.librecuts.ai.provider

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.tharunbirla.librecuts.models.SubtitleCue
import com.tharunbirla.librecuts.models.SubtitleWord
import com.tharunbirla.librecuts.models.TranscriptIssueTag
import com.tharunbirla.librecuts.models.TranscriptToken
import com.tharunbirla.librecuts.models.TranscriptTokenKind
import java.util.Locale

/**
 * Pure-Kotlin JSON parsers for Whisper (`verbose_json`), OpenAI-compatible (`chat/completions`),
 * and Anthropic Claude (`v1/messages`) tool calls and transcript disfluency annotations.
 */
object UniversalProviderParsers {

    private val COMMON_FILLERS = setOf(
        "um", "uh", "uhm", "umm", "er", "erm", "ah", "ahh", "hmm", "hm", "mm"
    )

    /**
     * Parses OpenAI/Groq Whisper `/audio/transcriptions?response_format=verbose_json` into word tokens.
     */
    fun parseWhisperWords(
        responseBody: String,
        chunkOffsetMs: Long,
        chunkIndex: Int
    ): Result<List<TranscriptToken>> {
        return try {
            val root = JsonParser.parseString(responseBody).asJsonObject
            val tokens = mutableListOf<TranscriptToken>()

            val wordsArr = root.getAsJsonArray("words")
            if (wordsArr != null && wordsArr.size() > 0) {
                for ((i, el) in wordsArr.withIndex()) {
                    if (!el.isJsonObject) continue
                    val obj = el.asJsonObject
                    val word = obj.get("word")?.asString?.trim().orEmpty()
                    if (word.isEmpty()) continue
                    val startMs = chunkOffsetMs + ((obj.get("start")?.asDouble ?: continue) * 1000.0).toLong()
                    val endMs = (chunkOffsetMs + ((obj.get("end")?.asDouble ?: (startMs / 1000.0 + 0.2)) * 1000.0).toLong())
                        .coerceAtLeast(startMs + 40L)
                    val normalized = word.lowercase(Locale.US).replace(Regex("[^a-z']"), "")
                    val isFiller = normalized in COMMON_FILLERS
                    tokens.add(
                        TranscriptToken(
                            id = "c${chunkIndex}_w$i",
                            text = word,
                            sourceStartMs = startMs,
                            sourceEndMs = endMs,
                            kind = if (isFiller) TranscriptTokenKind.FILLER else TranscriptTokenKind.WORD,
                            issueTag = if (isFiller) TranscriptIssueTag.FILLER else TranscriptIssueTag.NONE,
                            issueReason = if (isFiller) "Filler word" else null
                        )
                    )
                }
                return Result.success(tokens)
            }

            // Fallback: split `segments[]` evenly if a Whisper server didn't return word-level timestamps
            val segmentsArr = root.getAsJsonArray("segments")
            if (segmentsArr != null && segmentsArr.size() > 0) {
                var counter = 0
                for (el in segmentsArr) {
                    if (!el.isJsonObject) continue
                    val seg = el.asJsonObject
                    val text = seg.get("text")?.asString?.trim().orEmpty()
                    if (text.isEmpty()) continue
                    val segStart = chunkOffsetMs + ((seg.get("start")?.asDouble ?: continue) * 1000.0).toLong()
                    val segEnd = (chunkOffsetMs + ((seg.get("end")?.asDouble ?: 0.0) * 1000.0).toLong())
                        .coerceAtLeast(segStart + 200L)
                    val splitWords = text.split(Regex("\\s+")).filter { it.isNotBlank() }
                    val step = ((segEnd - segStart) / splitWords.size.coerceAtLeast(1)).coerceAtLeast(60L)
                    splitWords.forEachIndexed { idx, w ->
                        val s = segStart + idx * step
                        val e = (s + step).coerceAtMost(segEnd).coerceAtLeast(s + 40L)
                        val norm = w.lowercase(Locale.US).replace(Regex("[^a-z']"), "")
                        val isFiller = norm in COMMON_FILLERS
                        tokens.add(
                            TranscriptToken(
                                id = "c${chunkIndex}_w${counter++}",
                                text = w,
                                sourceStartMs = s,
                                sourceEndMs = e,
                                kind = if (isFiller) TranscriptTokenKind.FILLER else TranscriptTokenKind.WORD,
                                issueTag = if (isFiller) TranscriptIssueTag.FILLER else TranscriptIssueTag.NONE,
                                issueReason = if (isFiller) "Filler word" else null
                            )
                        )
                    }
                }
            }
            Result.success(tokens)
        } catch (e: Exception) {
            Result.failure(IllegalStateException("Failed to parse Whisper response: ${e.message}", e))
        }
    }

    /**
     * Parses Whisper `verbose_json` into SubtitleCues.
     * Prioritizes exact word-level `words[]` timestamps (returned by Groq/OpenAI Whisper when
     * `timestamp_granularities[]=word` is set) so 1-Word, 3-Word, and active-word highlight
     * templates stay frame-accurate. Falls back to `segments[]` only if `words[]` is absent.
     */
    fun parseWhisperCaptionCues(
        responseBody: String,
        chunkOffsetMs: Long
    ): Result<List<SubtitleCue>> {
        return try {
            val root = JsonParser.parseString(responseBody).asJsonObject
            val wordsArr = root.getAsJsonArray("words")
            if (wordsArr != null && wordsArr.size() > 0) {
                val parsedWords = mutableListOf<SubtitleWord>()
                for (el in wordsArr) {
                    if (!el.isJsonObject) continue
                    val obj = el.asJsonObject
                    val wordText = obj.get("word")?.asString?.trim().orEmpty()
                    if (wordText.isEmpty()) continue
                    val startSec = obj.get("start")?.asDouble ?: continue
                    val endSec = obj.get("end")?.asDouble ?: (startSec + 0.18)
                    val startMs = chunkOffsetMs + (startSec * 1000.0).toLong().coerceAtLeast(0L)
                    val endMs = (chunkOffsetMs + (endSec * 1000.0).toLong()).coerceAtLeast(startMs + 40L)
                    parsedWords.add(SubtitleWord(wordText, startMs, endMs))
                }
                if (parsedWords.isNotEmpty()) {
                    return Result.success(groupWordsIntoCaptionCues(parsedWords))
                }
            }

            // Fallback when a custom Whisper server only returns segment-level timestamps
            val cues = mutableListOf<SubtitleCue>()
            val segmentsArr = root.getAsJsonArray("segments")
            if (segmentsArr != null && segmentsArr.size() > 0) {
                for (el in segmentsArr) {
                    if (!el.isJsonObject) continue
                    val seg = el.asJsonObject
                    val text = seg.get("text")?.asString?.trim().orEmpty()
                    if (text.isEmpty()) continue
                    val startMs = chunkOffsetMs + ((seg.get("start")?.asDouble ?: continue) * 1000.0).toLong()
                    val endMs = (chunkOffsetMs + ((seg.get("end")?.asDouble ?: 0.0) * 1000.0).toLong())
                        .coerceAtLeast(startMs + 250L)

                    // Break long Whisper segments into CapCut-sized 5-7 word chunks
                    val words = text.split(Regex("\\s+")).filter { it.isNotBlank() }
                    if (words.size <= 7) {
                        cues.add(SubtitleCue(startMs, endMs, text))
                    } else {
                        val chunks = words.chunked(6)
                        val durPerChunk = ((endMs - startMs) / chunks.size).coerceAtLeast(250L)
                        chunks.forEachIndexed { idx, grp ->
                            val s = startMs + idx * durPerChunk
                            val e = if (idx == chunks.lastIndex) endMs else (s + durPerChunk)
                            cues.add(SubtitleCue(s, e.coerceAtLeast(s + 200L), grp.joinToString(" ")))
                        }
                    }
                }
            }
            Result.success(cues)
        } catch (e: Exception) {
            Result.failure(IllegalStateException("Failed to parse Whisper captions: ${e.message}", e))
        }
    }

    /**
     * Parses OpenAI / OpenRouter / NVIDIA NIM / Groq / Custom `/chat/completions` responses
     * supporting both native `tool_calls[]` and plain Q&A text replies.
     */
    fun parseOpenAiChatProposal(responseBody: String): Result<AiEditProposal> {
        return try {
            val root = JsonParser.parseString(responseBody).asJsonObject
            val choices = root.getAsJsonArray("choices")
                ?: return Result.failure(IllegalStateException("Missing choices in API response"))
            if (choices.size() == 0) {
                return Result.failure(IllegalStateException("Empty choices from API"))
            }
            val message = choices[0].asJsonObject.getAsJsonObject("message")
                ?: return Result.failure(IllegalStateException("Missing message in API response"))

            val textContent = message.get("content")?.takeIf { !it.isJsonNull }?.asString?.trim().orEmpty()
            val actions = mutableListOf<AiToolAction>()

            val toolCalls = message.getAsJsonArray("tool_calls")
            if (toolCalls != null) {
                for (el in toolCalls) {
                    if (!el.isJsonObject) continue
                    val fnObj = el.asJsonObject.getAsJsonObject("function") ?: continue
                    val fnName = fnObj.get("name")?.asString.orEmpty()
                    val argsRaw = fnObj.get("arguments")?.asString.orEmpty()
                    val argsJson = try {
                        JsonParser.parseString(argsRaw).asJsonObject
                    } catch (_: Exception) {
                        JsonObject()
                    }
                    parseCommonToolCall(fnName, argsJson)?.let { actions.add(it) }
                }
            }

            val summary = textContent.ifBlank {
                if (actions.isNotEmpty()) summarizeActions(actions) else "No edits proposed."
            }
            Result.success(AiEditProposal(summary = summary, actions = actions))
        } catch (e: Exception) {
            Result.failure(IllegalStateException("Failed to parse OpenAI-compatible response: ${e.message}", e))
        }
    }

    /**
     * Parses Anthropic Claude `/v1/messages` responses (`text` + `tool_use` content blocks).
     */
    fun parseAnthropicProposal(responseBody: String): Result<AiEditProposal> {
        return try {
            val root = JsonParser.parseString(responseBody).asJsonObject
            val contentArr = root.getAsJsonArray("content")
                ?: return Result.failure(IllegalStateException("Missing content in Claude response"))

            val textParts = mutableListOf<String>()
            val actions = mutableListOf<AiToolAction>()

            for (el in contentArr) {
                if (!el.isJsonObject) continue
                val block = el.asJsonObject
                when (block.get("type")?.asString) {
                    "text" -> block.get("text")?.asString?.trim()?.takeIf { it.isNotEmpty() }?.let { textParts.add(it) }
                    "tool_use" -> {
                        val name = block.get("name")?.asString.orEmpty()
                        val input = block.getAsJsonObject("input") ?: JsonObject()
                        parseCommonToolCall(name, input)?.let { actions.add(it) }
                    }
                }
            }

            val summary = textParts.joinToString("\n").ifBlank {
                if (actions.isNotEmpty()) summarizeActions(actions) else "No edits proposed."
            }
            Result.success(AiEditProposal(summary = summary, actions = actions))
        } catch (e: Exception) {
            Result.failure(IllegalStateException("Failed to parse Claude response: ${e.message}", e))
        }
    }

    /**
     * Applies LLM-returned JSON issue annotations (`{ issues: [{ start_token_id, end_token_id, category, reason }] }`)
     * onto Whisper-transcribed word tokens.
     */
    fun applyDisfluencyJsonToTokens(
        words: List<TranscriptToken>,
        rawTextJson: String
    ): List<TranscriptToken> {
        if (words.isEmpty() || rawTextJson.isBlank()) return words
        return try {
            val cleaned = stripCodeFences(rawTextJson)
            val startBrace = cleaned.indexOf('{')
            val endBrace = cleaned.lastIndexOf('}')
            if (startBrace < 0 || endBrace <= startBrace) return words

            val obj = JsonParser.parseString(cleaned.substring(startBrace, endBrace + 1)).asJsonObject
            val issuesArr = obj.getAsJsonArray("issues") ?: return words
            val idToIdx = words.withIndex().associate { it.value.id to it.index }
            val updated = words.toMutableList()

            for (el in issuesArr) {
                if (!el.isJsonObject) continue
                val issue = el.asJsonObject
                val startId = issue.get("start_token_id")?.asString ?: continue
                val endId = issue.get("end_token_id")?.asString ?: startId
                val sIdx = idToIdx[startId] ?: continue
                val eIdx = idToIdx[endId] ?: sIdx
                val cat = issue.get("category")?.asString?.uppercase(Locale.US).orEmpty()
                val tag = when {
                    cat.contains("FILLER") -> TranscriptIssueTag.FILLER
                    cat.contains("REPEAT") || cat.contains("RETAKE") -> TranscriptIssueTag.REPEATED_TAKE
                    else -> TranscriptIssueTag.FALSE_START
                }
                val reason = issue.get("reason")?.asString ?: tag.name
                for (i in minOf(sIdx, eIdx)..maxOf(sIdx, eIdx)) {
                    val tok = updated[i]
                    updated[i] = tok.copy(
                        kind = if (tag == TranscriptIssueTag.FILLER) TranscriptTokenKind.FILLER else tok.kind,
                        issueTag = tag,
                        issueReason = reason
                    )
                }
            }
            updated
        } catch (_: Exception) {
            words
        }
    }

    fun parseCommonToolCall(name: String, args: JsonObject): AiToolAction? {
        return when (name) {
            "delete_token_ranges" -> {
                val ranges = parseRanges(args)
                if (ranges.isNotEmpty()) AiToolAction.DeleteTokenRanges(ranges) else null
            }
            "restore_token_ranges" -> {
                val ranges = parseRanges(args)
                if (ranges.isNotEmpty()) AiToolAction.RestoreTokenRanges(ranges) else null
            }
            "keep_only_ranges" -> {
                val ranges = parseRanges(args)
                val reason = args.get("reason")?.asString
                if (ranges.isNotEmpty()) AiToolAction.KeepOnlyRanges(ranges, reason) else null
            }
            "highlight_token_ranges" -> {
                val ranges = parseRanges(args)
                if (ranges.isNotEmpty()) AiToolAction.HighlightRanges(ranges) else null
            }
            "generate_captions" -> AiToolAction.GenerateCaptions(
                fontSize = args.get("font_size")?.asInt?.coerceIn(14, 48) ?: 22,
                colorHex = args.get("color_hex")?.asString?.takeIf { it.startsWith("#") } ?: "#FFFFFF",
                backgroundColorHex = args.get("background_color_hex")?.asString ?: "#99000000",
                positionLabel = args.get("position")?.asString ?: "Bottom Center"
            )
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
            "set_speed" -> args.get("speed")?.asFloat?.coerceIn(0.25f, 4.0f)?.let { AiToolAction.SetSpeed(it) }
            "add_transitions" -> AiToolAction.AddTransitions(
                transitionType = args.get("transition_type")?.asString?.lowercase(Locale.US) ?: "fade",
                durationMs = args.get("duration_ms")?.asLong?.coerceIn(150L, 1500L) ?: 350L
            )
            else -> null
        }
    }

    private fun parseRanges(args: JsonObject): List<TokenIdRange> {
        val arr = args.getAsJsonArray("ranges") ?: return emptyList()
        val list = mutableListOf<TokenIdRange>()
        for (el in arr) {
            if (!el.isJsonObject) continue
            val obj = el.asJsonObject
            val s = obj.get("start_token_id")?.asString?.trim().orEmpty()
            val e = obj.get("end_token_id")?.asString?.trim()?.ifEmpty { s } ?: s
            if (s.isNotEmpty()) {
                list.add(TokenIdRange(s, e, obj.get("reason")?.asString))
            }
        }
        return list
    }

    fun buildOpenAiToolsArray(): JsonArray {
        fun rangeParams() = JsonObject().apply {
            addProperty("type", "object")
            add("properties", JsonObject().apply {
                add("ranges", JsonObject().apply {
                    addProperty("type", "array")
                    add("items", JsonObject().apply {
                        addProperty("type", "object")
                        add("properties", JsonObject().apply {
                            add("start_token_id", JsonObject().apply { addProperty("type", "string") })
                            add("end_token_id", JsonObject().apply { addProperty("type", "string") })
                            add("reason", JsonObject().apply { addProperty("type", "string") })
                        })
                        add("required", JsonArray().apply { add("start_token_id"); add("end_token_id") })
                    })
                })
            })
            add("required", JsonArray().apply { add("ranges") })
        }

        fun wrapFn(name: String, desc: String, params: JsonObject) = JsonObject().apply {
            addProperty("type", "function")
            add("function", JsonObject().apply {
                addProperty("name", name)
                addProperty("description", desc)
                add("parameters", params)
            })
        }

        return JsonArray().apply {
            add(wrapFn("delete_token_ranges", "Cut transcript token spans from the video timeline.", rangeParams()))
            add(wrapFn("restore_token_ranges", "Restore previously cut token spans.", rangeParams()))
            add(wrapFn("keep_only_ranges", "Keep ONLY these highlight spans and cut everything else.", rangeParams()))
            add(wrapFn("highlight_token_ranges", "Highlight key moments on the timeline without deleting anything.", rangeParams()))
            add(wrapFn("generate_captions", "Generate synced video subtitles.", JsonObject().apply {
                addProperty("type", "object")
                add("properties", JsonObject().apply {
                    add("font_size", JsonObject().apply { addProperty("type", "integer") })
                    add("color_hex", JsonObject().apply { addProperty("type", "string") })
                })
            }))
            add(wrapFn("set_speed", "Change video playback speed.", JsonObject().apply {
                addProperty("type", "object")
                add("properties", JsonObject().apply {
                    add("speed", JsonObject().apply { addProperty("type", "number") })
                })
                add("required", JsonArray().apply { add("speed") })
            }))
        }
    }

    fun buildAnthropicToolsArray(): JsonArray {
        val openAiTools = buildOpenAiToolsArray()
        val claudeTools = JsonArray()
        for (el in openAiTools) {
            val fn = el.asJsonObject.getAsJsonObject("function")
            claudeTools.add(JsonObject().apply {
                addProperty("name", fn.get("name").asString)
                addProperty("description", fn.get("description").asString)
                add("input_schema", fn.getAsJsonObject("parameters"))
            })
        }
        return claudeTools
    }

    /**
     * Groups exact per-word [SubtitleWord] timings into clean CapCut-sized 5-7 word sentence cues,
     * splitting naturally on punctuation or pauses (>450ms) while preserving every exact word timing.
     */
    fun groupWordsIntoCaptionCues(
        words: List<SubtitleWord>,
        maxWordsPerCue: Int = 6,
        maxCharsPerCue: Int = 38,
        maxGapMs: Long = 450L
    ): List<SubtitleCue> {
        if (words.isEmpty()) return emptyList()
        val sorted = words.sortedBy { it.startTimeMs }
        val cues = mutableListOf<SubtitleCue>()
        val group = mutableListOf<SubtitleWord>()
        var charLen = 0

        fun flush() {
            if (group.isEmpty()) return
            val text = group.joinToString(" ") { it.text }
            val start = group.first().startTimeMs
            val end = group.last().endTimeMs.coerceAtLeast(start + 120L)
            cues.add(SubtitleCue(start, end, text, group.toList()))
            group.clear()
            charLen = 0
        }

        for (w in sorted) {
            val gap = if (group.isNotEmpty()) w.startTimeMs - group.last().endTimeMs else 0L
            val prevEndsSentence = group.isNotEmpty() && group.last().text.let {
                it.endsWith(".") || it.endsWith("?") || it.endsWith("!")
            }
            val exceed = group.size >= maxWordsPerCue ||
                (charLen + w.text.length + 1 > maxCharsPerCue && group.isNotEmpty()) ||
                gap > maxGapMs ||
                prevEndsSentence
            if (exceed) flush()
            group.add(w)
            charLen += w.text.length + 1
        }
        flush()

        for (i in 0 until cues.size - 1) {
            if (cues[i].endTimeMs > cues[i + 1].startTimeMs) {
                val clampedEnd = cues[i + 1].startTimeMs.coerceAtLeast(cues[i].startTimeMs + 40L)
                cues[i] = cues[i].copy(endTimeMs = clampedEnd)
            }
        }
        return cues
    }

    /**
     * Parses OpenAI/Groq/OpenRouter/NVIDIA/Anthropic `GET /models` JSON (`{ data: [{ id }] }`).
     */
    fun parseOpenAiModelsList(responseBody: String, whisperOnly: Boolean = false): List<String> {
        return try {
            val root = JsonParser.parseString(responseBody).asJsonObject
            val arr = root.getAsJsonArray("data") ?: root.getAsJsonArray("models") ?: return emptyList()
            val ids = mutableListOf<String>()
            for (el in arr) {
                if (!el.isJsonObject) continue
                val id = (el.asJsonObject.get("id") ?: el.asJsonObject.get("name"))?.asString?.trim().orEmpty()
                if (id.isEmpty()) continue
                if (whisperOnly) {
                    if (id.contains("whisper", ignoreCase = true) || id.contains("transcribe", ignoreCase = true)) {
                        ids.add(id)
                    }
                } else {
                    ids.add(id)
                }
            }
            ids.distinct().sorted()
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun stripCodeFences(raw: String): String {
        val t = raw.trim()
        if (!t.startsWith("```")) return t
        val nl = t.indexOf('\n')
        val end = t.lastIndexOf("```")
        return if (nl != -1 && end > nl) t.substring(nl + 1, end).trim() else t
    }

    private fun summarizeActions(actions: List<AiToolAction>): String = actions.joinToString(" + ") {
        when (it) {
            is AiToolAction.DeleteTokenRanges -> "Cut ${it.ranges.size} section(s)"
            is AiToolAction.RestoreTokenRanges -> "Restore ${it.ranges.size} section(s)"
            is AiToolAction.KeepOnlyRanges -> "Keep ${it.ranges.size} highlight(s)"
            is AiToolAction.HighlightRanges -> "Highlight ${it.ranges.size} moment(s)"
            is AiToolAction.GenerateCaptions -> "Generate captions"
            is AiToolAction.AddTextOverlay -> "Add text \"${it.text}\""
            is AiToolAction.SetSpeed -> "Set speed ${it.speed}x"
            is AiToolAction.AddTransitions -> "Add ${it.transitionType} transitions"
        }
    }
}
