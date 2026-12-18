package com.tharunbirla.librecuts.ai.provider

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.tharunbirla.librecuts.models.TranscriptDocument
import com.tharunbirla.librecuts.models.TranscriptToken
import com.tharunbirla.librecuts.models.TranscriptTokenKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * Anthropic Claude Messages API client (`POST /v1/messages`) supporting native `tool_use`
 * for video timeline cuts, highlights, Q&A, and disfluency tagging.
 */
class AnthropicClaudeClient(
    private val baseUrl: String,
    private val apiKey: String,
    private val model: String,
    private val httpClient: OkHttpClient = defaultClient()
) {
    private val normalizedBase = baseUrl.trimEnd('/')

    suspend fun testConnection(): Result<String> = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) {
            return@withContext Result.failure(IllegalStateException("Claude API key is not configured."))
        }
        val payload = JsonObject().apply {
            addProperty("model", model)
            addProperty("max_tokens", 16)
            add("messages", JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("role", "user")
                    addProperty("content", "Reply OK.")
                })
            })
        }
        postMessages(payload.toString()).map { "Connected to $model" }
    }

    suspend fun listModels(): Result<List<String>> = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) {
            return@withContext Result.failure(IllegalStateException("Enter your Claude API key first."))
        }
        try {
            val req = Request.Builder()
                .url("$normalizedBase/models")
                .header("x-api-key", apiKey)
                .header("anthropic-version", "2023-06-01")
                .get()
                .build()
            httpClient.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    Result.failure(IllegalStateException("Claude API error (HTTP ${resp.code}): ${body.take(180)}"))
                } else {
                    Result.success(UniversalProviderParsers.parseOpenAiModelsList(body, whisperOnly = false))
                }
            }
        } catch (e: Exception) {
            Result.failure(IllegalStateException("Network error: ${e.message}", e))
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
            - For questions, answer concisely in 1-2 sentences with [M:SS] timestamps and do NOT call cut tools.
            - For highlighting moments, call `highlight_token_ranges`.
            - For cutting parts, call `delete_token_ranges` using exact `token_id` values.
            - For highlight reels, call `keep_only_ranges`.
            - For captions, call `generate_captions`.
        """.trimIndent()

        val payload = JsonObject().apply {
            addProperty("model", model)
            addProperty("max_tokens", 2048)
            addProperty("system", systemPrompt)
            add("tools", UniversalProviderParsers.buildAnthropicToolsArray())
            add("messages", JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("role", "user")
                    addProperty("content", "INDEXED TRANSCRIPT:\n$indexed\n\nUSER REQUEST:\n$userPrompt")
                })
            })
        }

        postMessages(payload.toString()).fold(
            onSuccess = { body -> UniversalProviderParsers.parseAnthropicProposal(body) },
            onFailure = { Result.failure(it) }
        )
    }

    suspend fun tagDisfluencies(words: List<TranscriptToken>): List<TranscriptToken> = withContext(Dispatchers.IO) {
        if (words.isEmpty()) return@withContext words
        val indexed = words.joinToString(" ") { "[${it.id}] ${it.text}" }
        val payload = JsonObject().apply {
            addProperty("model", model)
            addProperty("max_tokens", 2048)
            add("messages", JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("role", "user")
                    addProperty(
                        "content",
                        """
                            Analyze this transcript and identify filler words, false starts, and repeated weaker takes.
                            Return ONLY JSON: {"issues":[{"start_token_id":"...","end_token_id":"...","category":"FILLER|FALSE_START|REPEATED_TAKE","reason":"short reason"}]}

                            TRANSCRIPT:
                            $indexed
                        """.trimIndent()
                    )
                })
            })
        }

        val resp = postMessages(payload.toString()).getOrNull() ?: return@withContext words
        val text = try {
            val content = JsonParser.parseString(resp).asJsonObject.getAsJsonArray("content")
            content?.firstOrNull { it.isJsonObject && it.asJsonObject.get("type")?.asString == "text" }
                ?.asJsonObject?.get("text")?.asString.orEmpty()
        } catch (_: Exception) {
            ""
        }
        UniversalProviderParsers.applyDisfluencyJsonToTokens(words, text)
    }

    private fun postMessages(jsonBody: String): Result<String> {
        return try {
            val req = Request.Builder()
                .url("$normalizedBase/messages")
                .header("x-api-key", apiKey)
                .header("anthropic-version", "2023-06-01")
                .post(jsonBody.toRequestBody(JSON_MEDIA_TYPE))
                .build()

            httpClient.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val msg = try {
                        JsonParser.parseString(body).asJsonObject
                            .getAsJsonObject("error")?.get("message")?.asString ?: body.take(180)
                    } catch (_: Exception) {
                        body.take(180)
                    }
                    Result.failure(IllegalStateException("Claude API error (HTTP ${resp.code}): $msg"))
                } else {
                    Result.success(body)
                }
            }
        } catch (e: Exception) {
            Result.failure(IllegalStateException("Claude network error: ${e.message}", e))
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
