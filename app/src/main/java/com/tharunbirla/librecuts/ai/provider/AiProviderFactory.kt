package com.tharunbirla.librecuts.ai.provider

import com.tharunbirla.librecuts.ai.audio.PreparedAudioChunk
import com.tharunbirla.librecuts.ai.config.AiConfigStore
import com.tharunbirla.librecuts.ai.config.AiProviderPreset
import com.tharunbirla.librecuts.ai.config.AiWireProtocol
import com.tharunbirla.librecuts.ai.config.SttProviderPreset
import com.tharunbirla.librecuts.models.SubtitleCue
import com.tharunbirla.librecuts.models.TranscriptDocument

/**
 * Factory creating a provider-agnostic [AiEditingProvider] from [AiConfigStore].
 * Combines whichever LLM brain the user chose (Gemini, OpenAI, Claude, OpenRouter, NVIDIA NIM,
 * Groq, or Custom OpenAI-Compatible) with the configured Speech-to-Text engine (Auto, Gemini Audio,
 * Groq Whisper Turbo, OpenAI Whisper, or Custom Whisper).
 */
object AiProviderFactory {
    fun create(configStore: AiConfigStore): AiEditingProvider = UniversalAiEditingProvider(configStore)
}

class UniversalAiEditingProvider(
    private val configStore: AiConfigStore
) : AiEditingProvider {

    override suspend fun testConnection(): Result<String> {
        val preset = configStore.aiProviderPreset
        return when (preset.protocol) {
            AiWireProtocol.GEMINI -> buildGeminiClient(
                baseUrl = configStore.aiBaseUrl,
                apiKey = configStore.aiApiKey,
                model = configStore.aiModel
            ).testConnection()
            AiWireProtocol.OPENAI_COMPATIBLE -> OpenAiCompatibleClient(
                baseUrl = configStore.aiBaseUrl,
                apiKey = configStore.aiApiKey,
                model = configStore.aiModel
            ).testConnection()
            AiWireProtocol.ANTHROPIC -> AnthropicClaudeClient(
                baseUrl = configStore.aiBaseUrl,
                apiKey = configStore.aiApiKey,
                model = configStore.aiModel
            ).testConnection()
        }
    }

    override suspend fun analyzeAudioChunk(
        chunk: PreparedAudioChunk,
        chunkIndex: Int,
        totalChunks: Int
    ): Result<ChunkAnalysisResult> {
        return when (val stt = resolveSttBackend()) {
            is SttBackend.GeminiAudio -> {
                buildGeminiClient(stt.baseUrl, stt.apiKey, stt.model)
                    .analyzeAudioChunk(chunk, chunkIndex, totalChunks)
            }
            is SttBackend.WhisperApi -> {
                val whisperClient = OpenAiCompatibleClient(stt.baseUrl, stt.apiKey, stt.model)
                val wordsRes = whisperClient.transcribeWhisperWords(chunk, chunkIndex, stt.model)
                wordsRes.map { rawWords ->
                    // Run the user's chosen LLM brain over the Whisper words to tag fillers/retakes
                    val tagged = tagWordsWithActiveBrain(rawWords)
                    ChunkAnalysisResult(words = tagged, issues = emptyList())
                }
            }
            is SttBackend.NotConfigured -> Result.failure(IllegalStateException(stt.reason))
        }
    }

    override suspend fun generateCaptionsForChunk(chunk: PreparedAudioChunk): Result<List<SubtitleCue>> {
        return when (val stt = resolveSttBackend()) {
            is SttBackend.GeminiAudio -> {
                buildGeminiClient(stt.baseUrl, stt.apiKey, stt.model)
                    .generateCaptionsForChunk(chunk)
            }
            is SttBackend.WhisperApi -> {
                OpenAiCompatibleClient(stt.baseUrl, stt.apiKey, stt.model)
                    .transcribeWhisperCaptions(chunk, stt.model)
            }
            is SttBackend.NotConfigured -> Result.failure(IllegalStateException(stt.reason))
        }
    }

    override suspend fun planPromptEdits(
        userPrompt: String,
        transcript: TranscriptDocument,
        currentEditedDurationMs: Long
    ): Result<AiEditProposal> {
        val preset = configStore.aiProviderPreset
        return when (preset.protocol) {
            AiWireProtocol.GEMINI -> buildGeminiClient(
                baseUrl = configStore.aiBaseUrl,
                apiKey = configStore.aiApiKey,
                model = configStore.aiModel
            ).planPromptEdits(userPrompt, transcript, currentEditedDurationMs)

            AiWireProtocol.OPENAI_COMPATIBLE -> OpenAiCompatibleClient(
                baseUrl = configStore.aiBaseUrl,
                apiKey = configStore.aiApiKey,
                model = configStore.aiModel
            ).planPromptEdits(userPrompt, transcript, currentEditedDurationMs)

            AiWireProtocol.ANTHROPIC -> AnthropicClaudeClient(
                baseUrl = configStore.aiBaseUrl,
                apiKey = configStore.aiApiKey,
                model = configStore.aiModel
            ).planPromptEdits(userPrompt, transcript, currentEditedDurationMs)
        }
    }

    private suspend fun tagWordsWithActiveBrain(
        words: List<com.tharunbirla.librecuts.models.TranscriptToken>
    ): List<com.tharunbirla.librecuts.models.TranscriptToken> {
        if (words.isEmpty() || !configStore.hasAiConfigured()) return words
        return when (configStore.aiProviderPreset.protocol) {
            AiWireProtocol.OPENAI_COMPATIBLE -> OpenAiCompatibleClient(
                baseUrl = configStore.aiBaseUrl,
                apiKey = configStore.aiApiKey,
                model = configStore.aiModel
            ).tagDisfluencies(words)
            AiWireProtocol.ANTHROPIC -> AnthropicClaudeClient(
                baseUrl = configStore.aiBaseUrl,
                apiKey = configStore.aiApiKey,
                model = configStore.aiModel
            ).tagDisfluencies(words)
            AiWireProtocol.GEMINI -> words // Gemini audio pass already tags disfluencies directly
        }
    }

    private sealed class SttBackend {
        data class GeminiAudio(val baseUrl: String, val apiKey: String, val model: String) : SttBackend()
        data class WhisperApi(val baseUrl: String, val apiKey: String, val model: String) : SttBackend()
        data class NotConfigured(val reason: String) : SttBackend()
    }

    private fun resolveSttBackend(): SttBackend {
        val sttPreset = configStore.sttProviderPreset
        if (sttPreset != SttProviderPreset.AUTO) {
            val key = configStore.sttApiKey.ifBlank { configStore.aiApiKey }
            return when (sttPreset) {
                SttProviderPreset.GEMINI_AUDIO -> {
                    if (key.isBlank()) SttBackend.NotConfigured("Configure Gemini Audio key in App Settings → Transcription Engine")
                    else SttBackend.GeminiAudio(configStore.sttBaseUrl, key, configStore.sttModel)
                }
                SttProviderPreset.GROQ_WHISPER, SttProviderPreset.OPENAI_WHISPER, SttProviderPreset.CUSTOM_WHISPER -> {
                    if (sttPreset != SttProviderPreset.CUSTOM_WHISPER && key.isBlank()) {
                        SttBackend.NotConfigured("Configure ${sttPreset.displayName} API key in App Settings → Transcription Engine")
                    } else {
                        SttBackend.WhisperApi(configStore.sttBaseUrl, key, configStore.sttModel)
                    }
                }
                SttProviderPreset.AUTO -> SttBackend.NotConfigured("Unreachable")
            }
        }

        // AUTO mode: derive STT directly from the primary AI Provider when supported
        val main = configStore.aiProviderPreset
        return when {
            main == AiProviderPreset.GEMINI -> {
                if (configStore.aiApiKey.isBlank()) {
                    SttBackend.NotConfigured("Configure your AI Provider API key in App Settings")
                } else {
                    SttBackend.GeminiAudio(configStore.aiBaseUrl, configStore.aiApiKey, configStore.aiModel)
                }
            }
            main.supportsWhisperEndpoint -> {
                val whisperModel = main.defaultWhisperModel ?: "whisper-1"
                if (main != AiProviderPreset.CUSTOM && configStore.aiApiKey.isBlank()) {
                    SttBackend.NotConfigured("Configure ${main.displayName} API key in App Settings")
                } else {
                    SttBackend.WhisperApi(configStore.aiBaseUrl, configStore.aiApiKey, whisperModel)
                }
            }
            else -> {
                // Claude, OpenRouter, NVIDIA NIM are text/vision LLM APIs without a Whisper audio endpoint
                SttBackend.NotConfigured(
                    "${main.displayName} doesn't accept raw audio directly. Set a Transcription Engine (e.g. Groq Whisper, OpenAI Whisper, or Gemini Audio) in App Settings."
                )
            }
        }
    }

    private fun buildGeminiClient(baseUrl: String, apiKey: String, model: String): GeminiAiClient =
        GeminiAiClient(
            configStore = configStore,
            overrideBaseUrl = baseUrl,
            overrideApiKey = apiKey,
            overrideModel = model
        )
}
