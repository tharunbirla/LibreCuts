package com.tharunbirla.librecuts.ai.config

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/**
 * Provider-agnostic encrypted configuration store for BYOK AI models
 * (Gemini, OpenAI, Claude, OpenRouter, NVIDIA NIM, Groq, Custom OpenAI-Compatible),
 * optional Speech-to-Text engine (Whisper / Gemini), and Studio Audio Enhancer.
 */
class AiConfigStore(context: Context) {

    private val appContext = context.applicationContext

    private val plainPrefs: SharedPreferences =
        appContext.getSharedPreferences(PLAIN_PREFS_NAME, Context.MODE_PRIVATE)

    private val securePrefs: SharedPreferences by lazy {
        try {
            val masterKey = MasterKey.Builder(appContext)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                appContext,
                SECURE_PREFS_NAME,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (e: Exception) {
            Log.w(TAG, "EncryptedSharedPreferences unavailable, falling back to private prefs: ${e.message}")
            appContext.getSharedPreferences(SECURE_PREFS_FALLBACK, Context.MODE_PRIVATE)
        }
    }

    // ── Primary AI Editing Provider (LLM / Brain) ────────────────────────────

    var aiProviderPreset: AiProviderPreset
        get() = AiProviderPreset.fromId(plainPrefs.getString(KEY_AI_PROVIDER, AiProviderPreset.GEMINI.id))
        set(value) {
            plainPrefs.edit().putString(KEY_AI_PROVIDER, value.id).apply()
        }

    var aiBaseUrl: String
        get() = plainPrefs.getString(KEY_AI_BASE_URL, "")?.trim().orEmpty()
            .ifBlank { aiProviderPreset.defaultBaseUrl }
        set(value) {
            plainPrefs.edit().putString(KEY_AI_BASE_URL, value.trim().trimEnd('/')).apply()
        }

    var aiModel: String
        get() {
            val stored = plainPrefs.getString(KEY_AI_MODEL, "")?.trim().orEmpty()
            if (stored.isNotBlank()) return stored
            if (aiProviderPreset == AiProviderPreset.GEMINI) {
                val legacy = plainPrefs.getString(KEY_GEMINI_MODEL, "")?.trim().orEmpty()
                if (legacy.isNotBlank()) return legacy
            }
            return aiProviderPreset.defaultModel
        }
        set(value) {
            plainPrefs.edit().putString(KEY_AI_MODEL, value.trim()).apply()
        }

    var aiApiKey: String
        get() {
            val stored = securePrefs.getString(KEY_AI_API_KEY, "")?.trim().orEmpty()
            if (stored.isNotBlank()) return stored
            // Backward compatibility with previously saved Gemini key
            if (aiProviderPreset == AiProviderPreset.GEMINI) {
                return securePrefs.getString(KEY_GEMINI_API_KEY, "")?.trim().orEmpty()
            }
            return ""
        }
        set(value) {
            val trimmed = value.trim()
            securePrefs.edit().putString(KEY_AI_API_KEY, trimmed).apply()
            if (aiProviderPreset == AiProviderPreset.GEMINI) {
                securePrefs.edit().putString(KEY_GEMINI_API_KEY, trimmed).apply()
            }
        }

    // Legacy accessors preserved for compatibility
    var geminiApiKey: String
        get() = if (aiProviderPreset == AiProviderPreset.GEMINI) aiApiKey
        else securePrefs.getString(KEY_GEMINI_API_KEY, "")?.trim().orEmpty()
        set(value) {
            securePrefs.edit().putString(KEY_GEMINI_API_KEY, value.trim()).apply()
            if (aiProviderPreset == AiProviderPreset.GEMINI) {
                securePrefs.edit().putString(KEY_AI_API_KEY, value.trim()).apply()
            }
        }

    var geminiModel: String
        get() = if (aiProviderPreset == AiProviderPreset.GEMINI) aiModel
        else plainPrefs.getString(KEY_GEMINI_MODEL, DEFAULT_GEMINI_MODEL)?.ifBlank { DEFAULT_GEMINI_MODEL }
            ?: DEFAULT_GEMINI_MODEL
        set(value) {
            plainPrefs.edit().putString(KEY_GEMINI_MODEL, value.trim()).apply()
            if (aiProviderPreset == AiProviderPreset.GEMINI) {
                plainPrefs.edit().putString(KEY_AI_MODEL, value.trim()).apply()
            }
        }

    // ── Optional Speech-to-Text (Transcription / Captions) Provider ──────────

    var sttProviderPreset: SttProviderPreset
        get() = SttProviderPreset.fromId(plainPrefs.getString(KEY_STT_PROVIDER, SttProviderPreset.AUTO.id))
        set(value) {
            plainPrefs.edit().putString(KEY_STT_PROVIDER, value.id).apply()
        }

    var sttBaseUrl: String
        get() = plainPrefs.getString(KEY_STT_BASE_URL, "")?.trim().orEmpty()
            .ifBlank { sttProviderPreset.defaultBaseUrl }
        set(value) {
            plainPrefs.edit().putString(KEY_STT_BASE_URL, value.trim().trimEnd('/')).apply()
        }

    var sttModel: String
        get() = plainPrefs.getString(KEY_STT_MODEL, "")?.trim().orEmpty()
            .ifBlank { sttProviderPreset.defaultModel }
        set(value) {
            plainPrefs.edit().putString(KEY_STT_MODEL, value.trim()).apply()
        }

    var sttApiKey: String
        get() = securePrefs.getString(KEY_STT_API_KEY, "")?.trim().orEmpty()
        set(value) {
            securePrefs.edit().putString(KEY_STT_API_KEY, value.trim()).apply()
        }

    // ── Studio Audio Enhancer ────────────────────────────────────────────────

    var audioEnhancerProvider: String
        get() = plainPrefs.getString(KEY_ENHANCER_PROVIDER, PROVIDER_CLEANVOICE) ?: PROVIDER_CLEANVOICE
        set(value) {
            plainPrefs.edit().putString(KEY_ENHANCER_PROVIDER, value).apply()
        }

    var cleanvoiceApiKey: String
        get() = securePrefs.getString(KEY_CLEANVOICE_API_KEY, "")?.trim().orEmpty()
        set(value) {
            securePrefs.edit().putString(KEY_CLEANVOICE_API_KEY, value.trim()).apply()
        }

    var customEnhancerUrl: String
        get() = plainPrefs.getString(KEY_CUSTOM_ENHANCER_URL, "")?.trim().orEmpty()
        set(value) {
            plainPrefs.edit().putString(KEY_CUSTOM_ENHANCER_URL, value.trim()).apply()
        }

    var customEnhancerToken: String
        get() = securePrefs.getString(KEY_CUSTOM_ENHANCER_TOKEN, "")?.trim().orEmpty()
        set(value) {
            securePrefs.edit().putString(KEY_CUSTOM_ENHANCER_TOKEN, value.trim()).apply()
        }

    // ── DSP & Privacy Defaults ───────────────────────────────────────────────

    var defaultSilenceThresholdDb: Float
        get() = plainPrefs.getFloat(KEY_SILENCE_THRESHOLD_DB, -35f)
        set(value) {
            plainPrefs.edit().putFloat(KEY_SILENCE_THRESHOLD_DB, value.coerceIn(-60f, -15f)).apply()
        }

    var defaultMinSilenceMs: Long
        get() = plainPrefs.getLong(KEY_MIN_SILENCE_MS, 400L)
        set(value) {
            plainPrefs.edit().putLong(KEY_MIN_SILENCE_MS, value.coerceIn(150L, 3000L)).apply()
        }

    var defaultPaddingMs: Long
        get() = plainPrefs.getLong(KEY_PADDING_MS, 70L)
        set(value) {
            plainPrefs.edit().putLong(KEY_PADDING_MS, value.coerceIn(0L, 250L)).apply()
        }

    var microCrossfadeEnabled: Boolean
        get() = plainPrefs.getBoolean(KEY_MICRO_CROSSFADE, true)
        set(value) {
            plainPrefs.edit().putBoolean(KEY_MICRO_CROSSFADE, value).apply()
        }

    var hasAcceptedCloudDisclosure: Boolean
        get() = plainPrefs.getBoolean(KEY_CLOUD_DISCLOSURE, false)
        set(value) {
            plainPrefs.edit().putBoolean(KEY_CLOUD_DISCLOSURE, value).apply()
        }

    fun hasAiConfigured(): Boolean {
        // Local custom servers (e.g. Ollama) may not require an API key
        if (aiProviderPreset == AiProviderPreset.CUSTOM) return aiBaseUrl.isNotBlank() && aiModel.isNotBlank()
        return aiApiKey.isNotBlank()
    }

    fun hasGeminiKey(): Boolean = hasAiConfigured()

    fun hasAudioEnhancerConfigured(): Boolean = when (audioEnhancerProvider) {
        PROVIDER_CLEANVOICE -> cleanvoiceApiKey.isNotBlank()
        PROVIDER_CUSTOM_GPU -> customEnhancerUrl.isNotBlank()
        else -> false
    }

    fun activeProviderSummary(): String = "${aiProviderPreset.displayName} • $aiModel"

    companion object {
        private const val TAG = "AiConfigStore"
        private const val PLAIN_PREFS_NAME = "librecuts_ai_prefs"
        private const val SECURE_PREFS_NAME = "librecuts_ai_secure_prefs"
        private const val SECURE_PREFS_FALLBACK = "librecuts_ai_secure_fallback"

        private const val KEY_AI_PROVIDER = "ai_provider_preset"
        private const val KEY_AI_BASE_URL = "ai_base_url"
        private const val KEY_AI_MODEL = "ai_model"
        private const val KEY_AI_API_KEY = "ai_api_key"
        private const val KEY_STT_PROVIDER = "stt_provider_preset"
        private const val KEY_STT_BASE_URL = "stt_base_url"
        private const val KEY_STT_MODEL = "stt_model"
        private const val KEY_STT_API_KEY = "stt_api_key"

        private const val KEY_GEMINI_API_KEY = "gemini_api_key"
        private const val KEY_GEMINI_MODEL = "gemini_model"
        private const val KEY_ENHANCER_PROVIDER = "enhancer_provider"
        private const val KEY_CLEANVOICE_API_KEY = "cleanvoice_api_key"
        private const val KEY_CUSTOM_ENHANCER_URL = "custom_enhancer_url"
        private const val KEY_CUSTOM_ENHANCER_TOKEN = "custom_enhancer_token"
        private const val KEY_SILENCE_THRESHOLD_DB = "silence_threshold_db"
        private const val KEY_MIN_SILENCE_MS = "min_silence_ms"
        private const val KEY_PADDING_MS = "padding_ms"
        private const val KEY_MICRO_CROSSFADE = "micro_crossfade_enabled"
        private const val KEY_CLOUD_DISCLOSURE = "cloud_disclosure_accepted"

        const val DEFAULT_GEMINI_MODEL = "gemini-3.5-flash"
        const val PRO_GEMINI_MODEL = "gemini-3.5-flash"

        const val PROVIDER_CLEANVOICE = "cleanvoice"
        const val PROVIDER_CUSTOM_GPU = "custom_gpu"
    }
}
