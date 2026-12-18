package com.tharunbirla.librecuts.ai.provider

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.tharunbirla.librecuts.ai.audio.PreparedAudioChunk
import com.tharunbirla.librecuts.models.SubtitleCue
import com.tharunbirla.librecuts.models.TranscriptDocument
import com.tharunbirla.librecuts.models.TranscriptToken
import com.tharunbirla.librecuts.models.TranscriptTokenKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * Universal OpenAI-compatible client supporting:
 * - OpenAI (`api.openai.com/v1`)
 * - OpenRouter (`openrouter.ai/api/v1`)
 * - NVIDIA NIM (`integrate.api.nvidia.com/v1`)
 * - Groq (`api.groq.com/openai/v1`)
 * - Local / Custom servers (Ollama, LM Studio, vLLM, DeepSeek, Mistral, Together, etc.)
 * Also supports Whisper-compatible `/audio/transcriptions` for ultra-fast word-level timestamps & captions.
 */
class OpenAiCompatibleClient(
    private val baseUrl: String,
    private val apiKey: String,
    private val model: String,
    private val httpClient: OkHttpClient = defaultClient()
) {
    private val normalizedBase = baseUrl.trimEnd('/')

    suspend fun testConnection(): Result<String> = withContext(Dispatchers.IO) {
        if (model.contains("whisper", ignoreCase = true) || model.contains("transcribe", ignoreCase = true)) {
            return@withContext testWhisperConnection(model)
        }
        val payload = JsonObject().apply {
            addProperty("model", model)
            addProperty("max_tokens", 8)
            add("messages", JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("role", "user")
                    addProperty("content", "Reply OK.")
                })
            })
        }
        postJson("$normalizedBase/chat/completions", payload.toString()).map {
            "Connected to $model"
        }
    }

    suspend fun testWhisperConnection(whisperModel: String = model): Result<String> = withContext(Dispatchers.IO) {
        getJson("$normalizedBase/models").map { body ->
            val models = UniversalProviderParsers.parseOpenAiModelsList(body, whisperOnly = false)
            if (models.isEmpty() || models.any { it.equals(whisperModel, ignoreCase = true) }) {
                "Connected ($whisperModel ready)"
            } else {
                val whisperAvail = models.filter { it.contains("whisper", ignoreCase = true) }
                if (whisperAvail.isNotEmpty()) {
                    "Key valid! Available Whisper models: ${whisperAvail.take(3).joinToString(", ")}"
                } else {
                    "Key valid (model '$whisperModel' not listed — tap Fetch Models)"
                }
            }
        }
    }

    suspend fun listModels(whisperOnly: Boolean = false): Result<List<String>> = withContext(Dispatchers.IO) {
        getJson("$normalizedBase/models").map { body ->
            UniversalProviderParsers.parseOpenAiModelsList(body, whisperOnly = whisperOnly)
        }
    }

    suspend fun planPromptEdits(
        userPrompt: String,
        transcript: TranscriptDocument,
        currentEditedDurationMs: Long
    ): Result<AiEditProposal> = withContext(Dispatchers.IO) {
        val indexed = buildIndexedTranscript(transcript)
        val systemPrompt = """
            You are LibreCuts AI inside a non-destructive mobile video editor.
            Current edited video duration: ${currentEditedDurationMs / 1000.0}s (original: ${transcript.sourceDurationMs / 1000.0}s).
            Rules:
            - For questions (e.g. "what did I say?", "summarize"), answer concisely in 1-2 sentences with [M:SS] timestamps and do NOT call cut tools.
            - For highlighting moments, call `highlight_token_ranges`.
            - For cutting parts, call `delete_token_ranges` using exact `token_id` values.
            - For highlight reels (e.g. "60s highlight"), call `keep_only_ranges`.
            - For captions, call `generate_captions`.
        """.trimIndent()

        val payload = JsonObject().apply {
            addProperty("model", model)
            addProperty("temperature", 0.2)
            add("messages", JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("role", "system")
                    addProperty("content", systemPrompt)
                })
                add(JsonObject().apply {
                    addProperty("role", "user")
                    addProperty("content", "INDEXED TRANSCRIPT:\n$indexed\n\nUSER REQUEST:\n$userPrompt")
                })
            })
            add("tools", UniversalProviderParsers.buildOpenAiToolsArray())
            addProperty("tool_choice", "auto")
        }

        postJson("$normalizedBase/chat/completions", payload.toString()).fold(
            onSuccess = { body -> UniversalProviderParsers.parseOpenAiChatProposal(body) },
            onFailure = { Result.failure(it) }
        )
    }

    /**
     * Runs the LLM over a fast Whisper word transcript to tag FILLER, FALSE_START, and REPEATED_TAKE spans.
     */
    suspend fun tagDisfluencies(words: List<TranscriptToken>): List<TranscriptToken> = withContext(Dispatchers.IO) {
        if (words.isEmpty()) return@withContext words
        val indexed = words.joinToString(" ") { "[${it.id}] ${it.text}" }
        val prompt = """
            Analyze this video transcript and identify filler words (um, uh, like-as-filler), false starts (abandoned partial phrases), and repeated takes (earlier weaker attempt when the speaker immediately re-says the sentence better).
            Return ONLY JSON: {"issues":[{"start_token_id":"...","end_token_id":"...","category":"FILLER|FALSE_START|REPEATED_TAKE","reason":"short reason"}]}
            Never mark the final good take.

            TRANSCRIPT:
            $indexed
        """.trimIndent()

        val payload = JsonObject().apply {
            addProperty("model", model)
            addProperty("temperature", 0.1)
            add("messages", JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("role", "user")
                    addProperty("content", prompt)
                })
            })
        }

        val resp = postJson("$normalizedBase/chat/completions", payload.toString()).getOrNull() ?: return@withContext words
        val text = try {
            JsonParser.parseString(resp).asJsonObject
                .getAsJsonArray("choices")[0].asJsonObject
                .getAsJsonObject("message")
                .get("content")?.asString.orEmpty()
        } catch (_: Exception) {
            ""
        }
        UniversalProviderParsers.applyDisfluencyJsonToTokens(words, text)
    }

    /**
     * Transcribes an audio chunk using an OpenAI/Groq Whisper-compatible `/audio/transcriptions` endpoint.
     */
    suspend fun transcribeWhisperWords(
        chunk: PreparedAudioChunk,
        chunkIndex: Int,
        whisperModel: String
    ): Result<List<TranscriptToken>> = withContext(Dispatchers.IO) {
        executeWhisperMultipart(chunk, whisperModel).fold(
            onSuccess = { body -> UniversalProviderParsers.parseWhisperWords(body, chunk.startOffsetMs, chunkIndex) },
            onFailure = { Result.failure(it) }
        )
    }

    suspend fun transcribeWhisperCaptions(
        chunk: PreparedAudioChunk,
        whisperModel: String
    ): Result<List<SubtitleCue>> = withContext(Dispatchers.IO) {
        executeWhisperMultipart(chunk, whisperModel).fold(
            onSuccess = { body -> UniversalProviderParsers.parseWhisperCaptionCues(body, chunk.startOffsetMs) },
            onFailure = { Result.failure(it) }
        )
    }

    private fun executeWhisperMultipart(chunk: PreparedAudioChunk, whisperModel: String): Result<String> {
        return try {
            val multipart = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("file", chunk.file.name, chunk.file.asRequestBody("audio/mpeg".toMediaType()))
                .addFormDataPart("model", whisperModel)
                .addFormDataPart("response_format", "verbose_json")
                .addFormDataPart("temperature", "0")
                .addFormDataPart("timestamp_granularities[]", "word")
                .addFormDataPart("timestamp_granularities[]", "segment")
                .build()

            val reqBuilder = Request.Builder()
                .url("$normalizedBase/audio/transcriptions")
                .post(multipart)
            if (apiKey.isNotBlank()) {
                reqBuilder.header("Authorization", "Bearer $apiKey")
            }

            httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    Result.failure(IllegalStateException("Transcription API error (HTTP ${resp.code}): ${extractError(body)}"))
                } else {
                    Result.success(body)
                }
            }
        } catch (e: Exception) {
            Result.failure(IllegalStateException("Network error calling transcription API: ${e.message}", e))
        }
    }

    private fun getJson(url: String): Result<String> {
        return try {
            val reqBuilder = Request.Builder()
                .url(url)
                .get()
            if (apiKey.isNotBlank()) {
                reqBuilder.header("Authorization", "Bearer $apiKey")
            }
            if (normalizedBase.contains("openrouter.ai", ignoreCase = true)) {
                reqBuilder.header("HTTP-Referer", "https://github.com/tharunbirla/LibreCuts")
                reqBuilder.header("X-Title", "LibreCuts")
            }

            httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    Result.failure(IllegalStateException("API error (HTTP ${resp.code}): ${extractError(body)}"))
                } else {
                    Result.success(body)
                }
            }
        } catch (e: Exception) {
            Result.failure(IllegalStateException("Network error: ${e.message}", e))
        }
    }

    private fun postJson(url: String, jsonBody: String): Result<String> {
        return try {
            val reqBuilder = Request.Builder()
                .url(url)
                .post(jsonBody.toRequestBody(JSON_MEDIA_TYPE))
            if (apiKey.isNotBlank()) {
                reqBuilder.header("Authorization", "Bearer $apiKey")
            }
            if (normalizedBase.contains("openrouter.ai", ignoreCase = true)) {
                reqBuilder.header("HTTP-Referer", "https://github.com/tharunbirla/LibreCuts")
                reqBuilder.header("X-Title", "LibreCuts")
            }

            httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    Result.failure(IllegalStateException("API error (HTTP ${resp.code}): ${extractError(body)}"))
                } else {
                    Result.success(body)
                }
            }
        } catch (e: Exception) {
            Result.failure(IllegalStateException("Network error: ${e.message}", e))
        }
    }

    private fun extractError(body: String): String {
        return try {
            val obj = JsonParser.parseString(body).asJsonObject
            obj.getAsJsonObject("error")?.get("message")?.asString ?: body.take(180)
        } catch (_: Exception) {
            body.take(180)
        }
    }

    private fun buildIndexedTranscript(transcript: TranscriptDocument): String {
        val sb = StringBuilder()
        for (token in transcript.tokens) {
            if (token.kind == TranscriptTokenKind.SILENCE && token.isDeleted) continue
            val status = if (token.isDeleted) "CUT" else "KEEP"
            val tag = if (token.issueTag.name != "NONE") "|${token.issueTag.name}" else ""
            sb.append("[${token.id}|${token.sourceStartMs}-${token.sourceEndMs}ms|$status$tag] ${token.text} ")
        }
        return sb.toString().trim()
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(180, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .build()
    }
}
