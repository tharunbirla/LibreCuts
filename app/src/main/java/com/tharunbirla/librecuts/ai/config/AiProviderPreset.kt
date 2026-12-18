package com.tharunbirla.librecuts.ai.config

enum class AiWireProtocol {
    GEMINI,
    OPENAI_COMPATIBLE,
    ANTHROPIC
}

/**
 * Built-in presets for popular AI providers + Custom OpenAI-compatible servers (Ollama, LM Studio, vLLM, etc.).
 */
enum class AiProviderPreset(
    val id: String,
    val displayName: String,
    val protocol: AiWireProtocol,
    val defaultBaseUrl: String,
    val defaultModel: String,
    val suggestedModels: List<String>,
    val supportsNativeAudio: Boolean,
    val supportsWhisperEndpoint: Boolean,
    val defaultWhisperModel: String? = null
) {
    GEMINI(
        id = "gemini",
        displayName = "Google Gemini",
        protocol = AiWireProtocol.GEMINI,
        defaultBaseUrl = "https://generativelanguage.googleapis.com/v1beta",
        defaultModel = "gemini-3.5-flash",
        suggestedModels = listOf("gemini-3.5-flash", "gemini-3.5-flash-lite", "gemini-2.5-flash"),
        supportsNativeAudio = true,
        supportsWhisperEndpoint = false
    ),
    OPENAI(
        id = "openai",
        displayName = "OpenAI",
        protocol = AiWireProtocol.OPENAI_COMPATIBLE,
        defaultBaseUrl = "https://api.openai.com/v1",
        defaultModel = "gpt-4o-mini",
        suggestedModels = listOf("gpt-4o-mini", "gpt-4o", "gpt-4.1-mini", "gpt-4.1"),
        supportsNativeAudio = false,
        supportsWhisperEndpoint = true,
        defaultWhisperModel = "whisper-1"
    ),
    CLAUDE(
        id = "claude",
        displayName = "Anthropic Claude",
        protocol = AiWireProtocol.ANTHROPIC,
        defaultBaseUrl = "https://api.anthropic.com/v1",
        defaultModel = "claude-sonnet-4-20250514",
        suggestedModels = listOf("claude-sonnet-4-20250514", "claude-3-5-haiku-20241022", "claude-opus-4-20250514"),
        supportsNativeAudio = false,
        supportsWhisperEndpoint = false
    ),
    OPENROUTER(
        id = "openrouter",
        displayName = "OpenRouter",
        protocol = AiWireProtocol.OPENAI_COMPATIBLE,
        defaultBaseUrl = "https://openrouter.ai/api/v1",
        defaultModel = "google/gemini-2.5-flash",
        suggestedModels = listOf("google/gemini-2.5-flash", "anthropic/claude-sonnet-4", "openai/gpt-4o-mini", "meta-llama/llama-3.3-70b-instruct"),
        supportsNativeAudio = false,
        supportsWhisperEndpoint = false
    ),
    NVIDIA(
        id = "nvidia",
        displayName = "NVIDIA NIM",
        protocol = AiWireProtocol.OPENAI_COMPATIBLE,
        defaultBaseUrl = "https://integrate.api.nvidia.com/v1",
        defaultModel = "meta/llama-3.3-70b-instruct",
        suggestedModels = listOf("meta/llama-3.3-70b-instruct", "nvidia/llama-3.1-nemotron-70b-instruct", "qwen/qwen2.5-72b-instruct"),
        supportsNativeAudio = false,
        supportsWhisperEndpoint = false
    ),
    GROQ(
        id = "groq",
        displayName = "Groq",
        protocol = AiWireProtocol.OPENAI_COMPATIBLE,
        defaultBaseUrl = "https://api.groq.com/openai/v1",
        defaultModel = "llama-3.3-70b-versatile",
        suggestedModels = listOf("llama-3.3-70b-versatile", "llama-3.1-8b-instant"),
        supportsNativeAudio = false,
        supportsWhisperEndpoint = true,
        defaultWhisperModel = "whisper-large-v3-turbo"
    ),
    CUSTOM(
        id = "custom",
        displayName = "Custom (OpenAI-Compatible)",
        protocol = AiWireProtocol.OPENAI_COMPATIBLE,
        defaultBaseUrl = "http://localhost:11434/v1",
        defaultModel = "llama3.2",
        suggestedModels = emptyList(),
        supportsNativeAudio = false,
        supportsWhisperEndpoint = true,
        defaultWhisperModel = "whisper-1"
    );

    companion object {
        fun fromId(id: String?): AiProviderPreset =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: GEMINI
    }
}

enum class SttProviderPreset(
    val id: String,
    val displayName: String,
    val defaultBaseUrl: String,
    val defaultModel: String
) {
    AUTO("auto", "Auto (Same as AI Provider)", "", ""),
    GEMINI_TRANSCRIBE("gemini_transcribe", "Google Gemini Transcribe 1 (Word Sync)", "https://generativelanguage.googleapis.com/v1beta", "gemini-transcribe-1"),
    GROQ_WHISPER("groq_whisper", "Groq Whisper Turbo (Fastest Word Sync)", "https://api.groq.com/openai/v1", "whisper-large-v3-turbo"),
    OPENAI_WHISPER("openai_whisper", "OpenAI Whisper", "https://api.openai.com/v1", "whisper-1"),
    GEMINI_AUDIO("gemini_audio", "Google Gemini Audio (Flash)", "https://generativelanguage.googleapis.com/v1beta", "gemini-3.5-flash"),
    CUSTOM_WHISPER("custom_whisper", "Custom Whisper Endpoint", "http://localhost:8000/v1", "whisper-1");

    companion object {
        fun fromId(id: String?): SttProviderPreset =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: AUTO
    }
}
