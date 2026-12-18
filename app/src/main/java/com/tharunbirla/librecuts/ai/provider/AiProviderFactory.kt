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
 * Groq, or Custom OpenAI-Compatible) with the configured Speech-to-Text engine (Auto,
 * Gemini Transcribe 1, Groq Whisper Turbo, OpenAI Whisper, Gemini Audio, or Custom Whisper).
 */
object AiProviderFactory {
    fun create(configStore: AiConfigStore): AiEditingProvider = UniversalAiEditingProvider(configStore)

    /** Returns true when [sttPreset] shares the same vendor/account as [aiPreset] so reusing `aiApiKey` is valid. */
    fun canReusePrimaryKeyForStt(aiPreset: AiProviderPreset, sttPreset: SttProviderPreset): Boolean = when (sttPreset) {
        SttProviderPreset.AUTO -> true
        SttProviderPreset.GEMINI_TRANSCRIBE, SttProviderPreset.GEMINI_AUDIO -> aiPreset == AiProviderPreset.GEMINI
        SttProviderPreset.GROQ_WHISPER -> aiPreset == AiProviderPreset.GROQ
        SttProviderPreset.OPENAI_WHISPER -> aiPreset == AiProviderPreset.OPENAI
        SttProviderPreset.CUSTOM_WHISPER -> aiPreset == AiProviderPreset.CUSTOM
    }

    fun isWhisperBasedStt(configStore: AiConfigStore): Boolean {
        return when (configStore.sttProviderPreset) {
            SttProviderPreset.GROQ_WHISPER,
            SttProviderPreset.OPENAI_WHISPER,
            SttProviderPreset.CUSTOM_WHISPER -> true
            SttProviderPreset.GEMINI_TRANSCRIBE,
            SttProviderPreset.GEMINI_AUDIO -> false
            SttProviderPreset.AUTO -> configStore.aiProviderPreset.supportsWhisperEndpoint
        }
    }

    suspend fun fetchLiveModels(
        configStore: AiConfigStore,
        protocol: AiWireProtocol,
        baseUrl: String,
        apiKey: String,
        whisperOnly: Boolean = false,
        transcribePreferred: Boolean = false
    ): Result<List<String>> = when (protocol) {
        AiWireProtocol.GEMINI -> GeminiAiClient(
            configStore = configStore,
            overrideBaseUrl = baseUrl,
            overrideApiKey = apiKey,
            overrideModel = configStore.aiModel
        ).listModels(audioTranscribePreferred = transcribePreferred)

        AiWireProtocol.OPENAI_COMPATIBLE -> OpenAiCompatibleClient(
            baseUrl = baseUrl,
            apiKey = apiKey,
            model = ""
        ).listModels(whisperOnly = whisperOnly)

        AiWireProtocol.ANTHROPIC -> AnthropicClaudeClient(
            baseUrl = baseUrl,
            apiKey = apiKey,
            model = ""
        ).listModels()
    }

    suspend fun testSttConnection(
        configStore: AiConfigStore,
        preset: SttProviderPreset,
        baseUrl: String,
        model: String,
        explicitApiKey: String
    ): Result<String> {
        val effectiveKey = explicitApiKey.trim().ifBlank {
            if (canReusePrimaryKeyForStt(configStore.aiProviderPreset, preset)) configStore.aiApiKey else ""
        }
        return when (preset) {
            SttProviderPreset.GEMINI_TRANSCRIBE, SttProviderPreset.GEMINI_AUDIO -> {
                if (effectiveKey.isBlank()) {
                    Result.failure(IllegalStateException("Enter your Gemini API key."))
                } else {
                    GeminiAiClient(
                        configStore = configStore,
                        overrideBaseUrl = baseUrl.ifBlank { preset.defaultBaseUrl },
                        overrideApiKey = effectiveKey,
                        overrideModel = model.ifBlank { preset.defaultModel }
                    ).testConnection()
                }
            }
            SttProviderPreset.GROQ_WHISPER, SttProviderPreset.OPENAI_WHISPER, SttProviderPreset.CUSTOM_WHISPER -> {
                if (preset != SttProviderPreset.CUSTOM_WHISPER && effectiveKey.isBlank()) {
                    Result.failure(IllegalStateException("Enter your ${preset.displayName} API key."))
                } else {
                    OpenAiCompatibleClient(
                        baseUrl = baseUrl.ifBlank { preset.defaultBaseUrl },
                        apiKey = effectiveKey,
                        model = model.ifBlank { preset.defaultModel }
                    ).testWhisperConnection(model.ifBlank { preset.defaultModel })
                }
            }
            SttProviderPreset.AUTO -> create(configStore).testConnection()
        }
    }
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
                val modelForAnalysis = if (stt.model.contains("transcribe", ignoreCase = true)) {
                    // Use primary Gemini Flash model for full disfluency/retake analysis if available
                    configStore.aiModel.takeIf {
                        configStore.aiProviderPreset == AiProviderPreset.GEMINI &&
                            !it.contains("transcribe", ignoreCase = true)
                    } ?: AiConfigStore.DEFAULT_GEMINI_MODEL
                } else {
                    stt.model
                }
                buildGeminiClient(stt.baseUrl, stt.apiKey, modelForAnalysis)
                    .analyzeAudioChunk(chunk, chunkIndex, totalChunks)
            }
            is SttBackend.WhisperApi -> {
                val whisperClient = OpenAiCompatibleClient(stt.baseUrl, stt.apiKey, stt.model)
                val wordsRes = whisperClient.transcribeWhisperWords(chunk, chunkIndex, stt.model)
                wordsRes.map { rawWords ->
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
                val client = buildGeminiClient(stt.baseUrl, stt.apiKey, stt.model)
                if (stt.preferTranscribe1) {
                    val native = client.transcribeWithGeminiTranscribe1(chunk, stt.transcribeModel, stt.apiKey)
                    if (native.isSuccess) return native
                }
                client.generateCaptionsForChunk(chunk)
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
            AiWireProtocol.GEMINI -> words
        }
    }

    private sealed class SttBackend {
        data class GeminiAudio(
            val baseUrl: String,
            val apiKey: String,
            val model: String,
            val preferTranscribe1: Boolean = false,
            val transcribeModel: String = "gemini-transcribe-1"
        ) : SttBackend()

        data class WhisperApi(val baseUrl: String, val apiKey: String, val model: String) : SttBackend()
        data class NotConfigured(val reason: String) : SttBackend()
    }

    private fun resolveSttBackend(): SttBackend {
        val sttPreset = configStore.sttProviderPreset
        if (sttPreset != SttProviderPreset.AUTO) {
            val reusablePrimary = if (AiProviderFactory.canReusePrimaryKeyForStt(configStore.aiProviderPreset, sttPreset)) {
                configStore.aiApiKey
            } else {
                ""
            }
            val key = configStore.sttApiKey.ifBlank { reusablePrimary }
            return when (sttPreset) {
                SttProviderPreset.GEMINI_TRANSCRIBE -> {
                    if (key.isBlank()) {
                        SttBackend.NotConfigured("Enter your Gemini API key in Settings → Transcription Engine")
                    } else {
                        val fallbackFlash = configStore.aiModel.takeIf {
                            configStore.aiProviderPreset == AiProviderPreset.GEMINI &&
                                !it.contains("transcribe", ignoreCase = true)
                        } ?: AiConfigStore.DEFAULT_GEMINI_MODEL
                        SttBackend.GeminiAudio(
                            baseUrl = configStore.sttBaseUrl,
                            apiKey = key,
                            model = fallbackFlash,
                            preferTranscribe1 = true,
                            transcribeModel = configStore.sttModel.ifBlank { "gemini-transcribe-1" }
                        )
                    }
                }
                SttProviderPreset.GEMINI_AUDIO -> {
                    if (key.isBlank()) {
                        SttBackend.NotConfigured("Enter your Gemini API key in Settings → Transcription Engine")
                    } else {
                        SttBackend.GeminiAudio(
                            baseUrl = configStore.sttBaseUrl,
                            apiKey = key,
                            model = configStore.sttModel
                        )
                    }
                }
                SttProviderPreset.GROQ_WHISPER, SttProviderPreset.OPENAI_WHISPER, SttProviderPreset.CUSTOM_WHISPER -> {
                    if (sttPreset != SttProviderPreset.CUSTOM_WHISPER && key.isBlank()) {
                        SttBackend.NotConfigured("Enter your ${sttPreset.displayName} API key in Settings → Transcription Engine")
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
                    SttBackend.NotConfigured("Configure your Gemini API key in App Settings")
                } else {
                    SttBackend.GeminiAudio(
                        baseUrl = configStore.aiBaseUrl,
                        apiKey = configStore.aiApiKey,
                        model = configStore.aiModel,
                        preferTranscribe1 = true,
                        transcribeModel = "gemini-transcribe-1"
                    )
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
                SttBackend.NotConfigured(
                    "${main.displayName} doesn't accept raw audio directly. Set a Transcription Engine (Groq Whisper, Gemini Transcribe 1, or OpenAI Whisper) in App Settings."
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
