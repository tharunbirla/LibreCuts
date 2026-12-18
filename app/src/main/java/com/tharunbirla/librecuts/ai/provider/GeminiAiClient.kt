package com.tharunbirla.librecuts.ai.provider

import android.util.Base64
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.tharunbirla.librecuts.ai.audio.PreparedAudioChunk
import com.tharunbirla.librecuts.ai.config.AiConfigStore
import com.tharunbirla.librecuts.models.TranscriptDocument
import com.tharunbirla.librecuts.models.TranscriptTokenKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * BYOK Gemini REST API client (`generativelanguage.googleapis.com/v1beta`).
 * Uses strict JSON schema for anchored audio transcription + issue detection,
 * and Gemini Function Calling for natural-language timeline editing proposals.
 */
class GeminiAiClient(
    private val configStore: AiConfigStore,
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val overrideBaseUrl: String? = null,
    private val overrideApiKey: String? = null,
    private val overrideModel: String? = null
) : AiEditingProvider {

    private fun resolvedBaseUrl(): String = (overrideBaseUrl?.takeIf { it.isNotBlank() } ?: BASE_URL).trimEnd('/')
    private fun resolvedApiKey(): String = overrideApiKey?.takeIf { it.isNotBlank() } ?: configStore.geminiApiKey
    private fun resolvedModel(): String = overrideModel?.takeIf { it.isNotBlank() } ?: configStore.geminiModel

    override suspend fun testConnection(): Result<String> = withContext(Dispatchers.IO) {
        val apiKey = resolvedApiKey()
        if (apiKey.isBlank()) {
            return@withContext Result.failure(IllegalStateException("Gemini API key is not configured."))
        }
        val model = resolvedModel()
        if (model.contains("transcribe", ignoreCase = true)) {
            // Transcribe models require audio for generateContent; verify via GET /models/{model}
            val url = "${resolvedBaseUrl()}/models/$model?key=$apiKey"
            return@withContext executeGet(url).map { "Connected to $model" }
        }
        val url = "${resolvedBaseUrl()}/models/$model:generateContent?key=$apiKey"
        val payload = JsonObject().apply {
            add("contents", JsonArray().apply {
                add(JsonObject().apply {
                    add("parts", JsonArray().apply {
                        add(JsonObject().apply { addProperty("text", "Reply with OK.") })
                    })
                })
            })
        }
        executePost(url, payload.toString()).map { "Connected to $model" }
    }

    suspend fun listModels(audioTranscribePreferred: Boolean = false): Result<List<String>> = withContext(Dispatchers.IO) {
        val apiKey = resolvedApiKey()
        if (apiKey.isBlank()) {
            return@withContext Result.failure(IllegalStateException("Enter your Gemini API key first."))
        }
        val url = "${resolvedBaseUrl()}/models?key=$apiKey&pageSize=100"
        executeGet(url).map { body ->
            val all = GeminiResponseParser.parseGeminiModelsList(body)
            if (audioTranscribePreferred) {
                val transcribeFirst = all.filter { it.contains("transcribe", ignoreCase = true) }
                val others = all.filterNot { it.contains("transcribe", ignoreCase = true) }
                transcribeFirst + others
            } else {
                all
            }
        }
    }

    override suspend fun analyzeAudioChunk(
        chunk: PreparedAudioChunk,
        chunkIndex: Int,
        totalChunks: Int
    ): Result<ChunkAnalysisResult> = withContext(Dispatchers.IO) {
        val apiKey = resolvedApiKey()
        if (apiKey.isBlank()) {
            return@withContext Result.failure(IllegalStateException("Gemini API key is required for AI transcription."))
        }

        val audioBytes = chunk.file.readBytes()
        val base64Audio = Base64.encodeToString(audioBytes, Base64.NO_WRAP)
        val chunkDurMs = (chunk.endOffsetMs - chunk.startOffsetMs).coerceAtLeast(1L)

        val anchorText = if (chunk.localSpeechIslands.isNotEmpty()) {
            chunk.localSpeechIslands.joinToString(", ") { "[${it.startMs}-${it.endMs}ms]" }
        } else {
            "[0-${chunkDurMs}ms]"
        }

        val instruction = """
            You are a precision video-editing audio transcription and rough-cut analyzer.
            Listen carefully to this audio clip (chunk ${chunkIndex + 1}/$totalChunks, total duration ${chunkDurMs}ms).
            Acoustic DSP detected speech activity inside these exact local millisecond windows:
            $anchorText

            Tasks:
            1. Produce an accurate word-by-word transcript in `words`, anchoring `start_ms` and `end_ms` (local to this chunk: 0..$chunkDurMs) inside the acoustic speech windows above.
            2. Flag filler words ("um", "uh", "erm", "like" used as filler, "you know", vocal stumbles) with `is_filler: true` AND record them in `issues` with category `FILLER`.
            3. Detect false starts (abandoned partial sentences, stutters where the speaker restarts) in `issues` with category `FALSE_START`.
            4. Detect repeated takes (where the speaker says the same idea/sentence twice to get a better delivery) and mark the weaker/abandoned earlier take in `issues` with category `REPEATED_TAKE`, explaining briefly in `reason`.
            5. Never mark the final good take as a repeated take. Keep timestamps tight to the spoken audio.
        """.trimIndent()

        val payload = JsonObject().apply {
            add("contents", JsonArray().apply {
                add(JsonObject().apply {
                    add("parts", JsonArray().apply {
                        add(JsonObject().apply { addProperty("text", instruction) })
                        add(JsonObject().apply {
                            add("inline_data", JsonObject().apply {
                                addProperty("mime_type", "audio/mp3")
                                addProperty("data", base64Audio)
                            })
                        })
                    })
                })
            })
            add("generationConfig", JsonObject().apply {
                addProperty("temperature", 0.1)
                addProperty("responseMimeType", "application/json")
                add("responseSchema", buildAudioAnalysisSchema())
                if (resolvedModel().contains("2.5-flash", ignoreCase = true)) {
                    add("thinkingConfig", JsonObject().apply { addProperty("thinkingBudget", 0) })
                }
            })
        }

        val model = resolvedModel()
        val url = "${resolvedBaseUrl()}/models/$model:generateContent?key=$apiKey"
        executePost(url, payload.toString()).fold(
            onSuccess = { body ->
                GeminiResponseParser.parseChunkAnalysisResponse(
                    responseBody = body,
                    chunkOffsetMs = chunk.startOffsetMs,
                    chunkDurationMs = chunkDurMs,
                    chunkIndex = chunkIndex
                )
            },
            onFailure = { Result.failure(it) }
        )
    }

    /**
     * Generates synced captions for [chunk].
     * - When the active model is `gemini-transcribe-1` (or contains "transcribe"), calls Google's
     *   native word-level transcription config (`audioTranscriptionConfig.wordTimestamp = true`).
     * - Otherwise uses speech-island-anchored JSON captions with `localSpeechIslands` so downstream
     *   10ms acoustic alignment snaps every word tightly to vocal energy.
     */
    override suspend fun generateCaptionsForChunk(
        chunk: PreparedAudioChunk
    ): Result<List<com.tharunbirla.librecuts.models.SubtitleCue>> = withContext(Dispatchers.IO) {
        val apiKey = resolvedApiKey()
        if (apiKey.isBlank()) {
            return@withContext Result.failure(IllegalStateException("Gemini API key is required."))
        }

        val model = resolvedModel()
        if (model.contains("transcribe", ignoreCase = true)) {
            val nativeResult = transcribeWithGeminiTranscribe1(chunk, model, apiKey)
            if (nativeResult.isSuccess) return@withContext nativeResult
        }

        val audioBytes = chunk.file.readBytes()
        val base64Audio = Base64.encodeToString(audioBytes, Base64.NO_WRAP)
        val chunkDurMs = (chunk.endOffsetMs - chunk.startOffsetMs).coerceAtLeast(1L)

        val anchorHint = if (chunk.localSpeechIslands.isNotEmpty()) {
            val windows = chunk.localSpeechIslands.joinToString(", ") { "[${it.startMs}-${it.endMs}ms]" }
            "Acoustic DSP detected speech inside these exact local windows: $windows. Anchor start_ms and end_ms tightly inside those windows."
        } else {
            "Skip pure silence."
        }

        val instruction = """
            Transcribe the speech in this audio into short, punchy video subtitle chunks (4 to 6 words each).
            Return timestamps `start_ms` and `end_ms` in local milliseconds (0..$chunkDurMs).
            $anchorHint
            Keep punctuation natural and clean.
        """.trimIndent()

        val schema = JsonObject().apply {
            addProperty("type", "OBJECT")
            add("properties", JsonObject().apply {
                add("cues", JsonObject().apply {
                    addProperty("type", "ARRAY")
                    add("items", JsonObject().apply {
                        addProperty("type", "OBJECT")
                        add("properties", JsonObject().apply {
                            add("start_ms", JsonObject().apply { addProperty("type", "INTEGER") })
                            add("end_ms", JsonObject().apply { addProperty("type", "INTEGER") })
                            add("text", JsonObject().apply { addProperty("type", "STRING") })
                        })
                        add("required", JsonArray().apply { add("start_ms"); add("end_ms"); add("text") })
                    })
                })
            })
            add("required", JsonArray().apply { add("cues") })
        }

        val payload = JsonObject().apply {
            add("contents", JsonArray().apply {
                add(JsonObject().apply {
                    add("parts", JsonArray().apply {
                        add(JsonObject().apply { addProperty("text", instruction) })
                        add(JsonObject().apply {
                            add("inline_data", JsonObject().apply {
                                addProperty("mime_type", "audio/mp3")
                                addProperty("data", base64Audio)
                            })
                        })
                    })
                })
            })
            add("generationConfig", JsonObject().apply {
                addProperty("temperature", 0.1)
                addProperty("responseMimeType", "application/json")
                add("responseSchema", schema)
                if (model.contains("2.5-flash", ignoreCase = true)) {
                    add("thinkingConfig", JsonObject().apply { addProperty("thinkingBudget", 0) })
                }
            })
        }

        val url = "${resolvedBaseUrl()}/models/$model:generateContent?key=$apiKey"
        executePost(url, payload.toString()).fold(
            onSuccess = { body ->
                GeminiResponseParser.parseFastCaptionResponse(body, chunk.startOffsetMs, chunkDurMs)
            },
            onFailure = { Result.failure(it) }
        )
    }

    /**
     * Dedicated `gemini-transcribe-1` request returning native word-level timestamps
     * (`audioTranscriptionMetadata.wordInfo[]`) via a standard Gemini API key.
     */
    suspend fun transcribeWithGeminiTranscribe1(
        chunk: PreparedAudioChunk,
        transcribeModel: String = "gemini-transcribe-1",
        apiKeyOverride: String? = null
    ): Result<List<com.tharunbirla.librecuts.models.SubtitleCue>> = withContext(Dispatchers.IO) {
        val apiKey = apiKeyOverride?.takeIf { it.isNotBlank() } ?: resolvedApiKey()
        if (apiKey.isBlank()) {
            return@withContext Result.failure(IllegalStateException("Gemini API key is required."))
        }
        val audioBytes = chunk.file.readBytes()
        val base64Audio = Base64.encodeToString(audioBytes, Base64.NO_WRAP)

        val payload = JsonObject().apply {
            add("contents", JsonArray().apply {
                add(JsonObject().apply {
                    add("parts", JsonArray().apply {
                        add(JsonObject().apply {
                            add("inlineData", JsonObject().apply {
                                addProperty("mimeType", "audio/mp3")
                                addProperty("data", base64Audio)
                            })
                        })
                    })
                })
            })
            add("generationConfig", JsonObject().apply {
                add("audioTranscriptionConfig", JsonObject().apply {
                    addProperty("wordTimestamp", true)
                })
            })
        }

        val url = "${resolvedBaseUrl()}/models/$transcribeModel:generateContent?key=$apiKey"
        executePost(url, payload.toString()).fold(
            onSuccess = { body ->
                GeminiResponseParser.parseGeminiTranscribe1Response(body, chunk.startOffsetMs)
            },
            onFailure = { Result.failure(it) }
        )
    }

    override suspend fun planPromptEdits(
        userPrompt: String,
        transcript: TranscriptDocument,
        currentEditedDurationMs: Long
    ): Result<AiEditProposal> = withContext(Dispatchers.IO) {
        val apiKey = resolvedApiKey()
        if (apiKey.isBlank()) {
            return@withContext Result.failure(IllegalStateException("Gemini API key is required for AI prompt editing."))
        }

        val indexedTranscript = buildIndexedTranscriptPrompt(transcript)
        val systemPrompt = """
            You are LibreCuts AI, integrated directly inside a non-destructive mobile video timeline.
            Current edited video duration: ${currentEditedDurationMs / 1000.0}s (original: ${transcript.sourceDurationMs / 1000.0}s).

            Rules:
            - If the user asks a QUESTION (e.g., "what did I say about X?", "summarize this", "where did I mess up?"), answer briefly (1-3 short sentences) and include timestamps in [M:SS] format so the user can tap to jump on the timeline. Do NOT call destructive cut tools for pure questions.
            - If the user asks to HIGHLIGHT moments (e.g., "highlight the best parts", "find the hook"), call `highlight_token_ranges` (marks glowing highlights on the timeline without deleting anything).
            - If the user asks to CUT or REMOVE parts, call `delete_token_ranges` using exact `token_id` values.
            - If the user asks for a short highlight reel / summary cut (e.g., "make a 45s highlight cut"), call `keep_only_ranges`.
            - If the user asks for captions/subtitles, call `generate_captions`.
            - Keep text replies ultra-concise (1-2 sentences max).
        """.trimIndent()

        val payload = JsonObject().apply {
            add("systemInstruction", JsonObject().apply {
                add("parts", JsonArray().apply {
                    add(JsonObject().apply { addProperty("text", systemPrompt) })
                })
            })
            add("contents", JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("role", "user")
                    add("parts", JsonArray().apply {
                        add(JsonObject().apply {
                            addProperty(
                                "text",
                                "INDEXED TRANSCRIPT:\n$indexedTranscript\n\nUSER EDIT REQUEST:\n$userPrompt"
                            )
                        })
                    })
                })
            })
            add("tools", JsonArray().apply {
                add(JsonObject().apply {
                    add("functionDeclarations", buildEditToolDeclarations())
                })
            })
            add("generationConfig", JsonObject().apply {
                addProperty("temperature", 0.2)
            })
        }

        val model = resolvedModel()
        val url = "${resolvedBaseUrl()}/models/$model:generateContent?key=$apiKey"
        executePost(url, payload.toString()).fold(
            onSuccess = { body -> GeminiResponseParser.parsePromptEditResponse(body) },
            onFailure = { Result.failure(it) }
        )
    }

    private fun buildIndexedTranscriptPrompt(transcript: TranscriptDocument): String {
        val sb = StringBuilder()
        for (token in transcript.tokens) {
            if (token.kind == TranscriptTokenKind.SILENCE && token.isDeleted) continue
            val status = if (token.isDeleted) "CUT" else "KEEP"
            val tag = if (token.issueTag.name != "NONE") "|${token.issueTag.name}" else ""
            sb.append("[${token.id}|${token.sourceStartMs}-${token.sourceEndMs}ms|$status$tag] ${token.text} ")
        }
        return sb.toString().trim()
    }

    private fun executeGet(url: String): Result<String> {
        return try {
            val request = Request.Builder()
                .url(url)
                .get()
                .build()
            httpClient.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    val safeMsg = extractApiErrorMessage(body) ?: "HTTP ${response.code}: ${response.message}"
                    Result.failure(IllegalStateException("Gemini API error: $safeMsg"))
                } else {
                    Result.success(body)
                }
            }
        } catch (e: Exception) {
            Result.failure(IllegalStateException("Network error calling Gemini API: ${e.message}", e))
        }
    }

    private fun executePost(url: String, jsonBody: String): Result<String> {
        return try {
            val request = Request.Builder()
                .url(url)
                .post(jsonBody.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            httpClient.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    val safeMsg = extractApiErrorMessage(body) ?: "HTTP ${response.code}: ${response.message}"
                    Result.failure(IllegalStateException("Gemini API error: $safeMsg"))
                } else {
                    Result.success(body)
                }
            }
        } catch (e: Exception) {
            Result.failure(IllegalStateException("Network error calling Gemini API: ${e.message}", e))
        }
    }

    private fun extractApiErrorMessage(body: String): String? {
        return try {
            val obj = com.google.gson.JsonParser.parseString(body).asJsonObject
            obj.getAsJsonObject("error")?.get("message")?.asString
        } catch (_: Exception) {
            null
        }
    }

    private fun buildAudioAnalysisSchema(): JsonObject {
        fun prop(type: String, desc: String? = null) = JsonObject().apply {
            addProperty("type", type)
            if (desc != null) addProperty("description", desc)
        }

        return JsonObject().apply {
            addProperty("type", "OBJECT")
            add("properties", JsonObject().apply {
                add("words", JsonObject().apply {
                    addProperty("type", "ARRAY")
                    add("items", JsonObject().apply {
                        addProperty("type", "OBJECT")
                        add("properties", JsonObject().apply {
                            add("text", prop("STRING"))
                            add("start_ms", prop("INTEGER"))
                            add("end_ms", prop("INTEGER"))
                            add("is_filler", prop("BOOLEAN"))
                        })
                        add("required", JsonArray().apply {
                            add("text"); add("start_ms"); add("end_ms"); add("is_filler")
                        })
                    })
                })
                add("issues", JsonObject().apply {
                    addProperty("type", "ARRAY")
                    add("items", JsonObject().apply {
                        addProperty("type", "OBJECT")
                        add("properties", JsonObject().apply {
                            add("start_ms", prop("INTEGER"))
                            add("end_ms", prop("INTEGER"))
                            add("category", JsonObject().apply {
                                addProperty("type", "STRING")
                                add("enum", JsonArray().apply {
                                    add("FILLER"); add("FALSE_START"); add("REPEATED_TAKE")
                                })
                            })
                            add("reason", prop("STRING"))
                        })
                        add("required", JsonArray().apply {
                            add("start_ms"); add("end_ms"); add("category"); add("reason")
                        })
                    })
                })
            })
            add("required", JsonArray().apply { add("words"); add("issues") })
        }
    }

    private fun buildEditToolDeclarations(): JsonArray {
        fun rangeArraySchema() = JsonObject().apply {
            addProperty("type", "OBJECT")
            add("properties", JsonObject().apply {
                add("ranges", JsonObject().apply {
                    addProperty("type", "ARRAY")
                    add("items", JsonObject().apply {
                        addProperty("type", "OBJECT")
                        add("properties", JsonObject().apply {
                            add("start_token_id", JsonObject().apply { addProperty("type", "STRING") })
                            add("end_token_id", JsonObject().apply { addProperty("type", "STRING") })
                            add("reason", JsonObject().apply { addProperty("type", "STRING") })
                        })
                        add("required", JsonArray().apply { add("start_token_id"); add("end_token_id") })
                    })
                })
            })
            add("required", JsonArray().apply { add("ranges") })
        }

        return JsonArray().apply {
            add(JsonObject().apply {
                addProperty("name", "delete_token_ranges")
                addProperty("description", "Mark specific spans of transcript tokens for removal from the video timeline.")
                add("parameters", rangeArraySchema())
            })
            add(JsonObject().apply {
                addProperty("name", "restore_token_ranges")
                addProperty("description", "Restore previously cut transcript token spans back onto the timeline.")
                add("parameters", rangeArraySchema())
            })
            add(JsonObject().apply {
                addProperty("name", "keep_only_ranges")
                addProperty("description", "Keep ONLY the listed highlight ranges and cut everything else (ideal for highlight reels/summaries).")
                add("parameters", rangeArraySchema())
            })
            add(JsonObject().apply {
                addProperty("name", "highlight_token_ranges")
                addProperty("description", "Mark key moments or highlights directly on the timeline without deleting other parts.")
                add("parameters", rangeArraySchema())
            })
            add(JsonObject().apply {
                addProperty("name", "generate_captions")
                addProperty("description", "Generate synced on-screen subtitles/captions from the remaining active transcript.")
                add("parameters", JsonObject().apply {
                    addProperty("type", "OBJECT")
                    add("properties", JsonObject().apply {
                        add("font_size", JsonObject().apply { addProperty("type", "INTEGER") })
                        add("color_hex", JsonObject().apply { addProperty("type", "STRING") })
                        add("background_color_hex", JsonObject().apply { addProperty("type", "STRING") })
                        add("position", JsonObject().apply { addProperty("type", "STRING") })
                    })
                })
            })
            add(JsonObject().apply {
                addProperty("name", "add_text_overlay")
                addProperty("description", "Place a title or callout text overlay spanning specific transcript tokens.")
                add("parameters", JsonObject().apply {
                    addProperty("type", "OBJECT")
                    add("properties", JsonObject().apply {
                        add("text", JsonObject().apply { addProperty("type", "STRING") })
                        add("start_token_id", JsonObject().apply { addProperty("type", "STRING") })
                        add("end_token_id", JsonObject().apply { addProperty("type", "STRING") })
                        add("position", JsonObject().apply { addProperty("type", "STRING") })
                        add("color_hex", JsonObject().apply { addProperty("type", "STRING") })
                        add("font_size", JsonObject().apply { addProperty("type", "INTEGER") })
                    })
                    add("required", JsonArray().apply { add("text"); add("start_token_id"); add("end_token_id") })
                })
            })
            add(JsonObject().apply {
                addProperty("name", "set_speed")
                addProperty("description", "Adjust playback speed of the edited video (e.g., 1.15 for snappier pacing).")
                add("parameters", JsonObject().apply {
                    addProperty("type", "OBJECT")
                    add("properties", JsonObject().apply {
                        add("speed", JsonObject().apply { addProperty("type", "NUMBER") })
                    })
                    add("required", JsonArray().apply { add("speed") })
                })
            })
            add(JsonObject().apply {
                addProperty("name", "add_transitions")
                addProperty("description", "Apply a transition effect (e.g., fade, dissolve, zoomin) between cut segments.")
                add("parameters", JsonObject().apply {
                    addProperty("type", "OBJECT")
                    add("properties", JsonObject().apply {
                        add("transition_type", JsonObject().apply { addProperty("type", "STRING") })
                        add("duration_ms", JsonObject().apply { addProperty("type", "INTEGER") })
                    })
                    add("required", JsonArray().apply { add("transition_type") })
                })
            })
        }
    }

    companion object {
        private const val BASE_URL = "https://generativelanguage.googleapis.com/v1beta"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(180, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .build()
    }
}
