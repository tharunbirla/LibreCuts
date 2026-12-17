package com.tharunbirla.librecuts.ai.ui

import android.content.Context
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.tharunbirla.librecuts.ai.audio.CleanvoiceAudioEnhancer
import com.tharunbirla.librecuts.ai.audio.CustomEndpointAudioEnhancer
import com.tharunbirla.librecuts.ai.config.AiConfigStore
import com.tharunbirla.librecuts.ai.config.AiProviderPreset
import com.tharunbirla.librecuts.ai.config.SttProviderPreset
import com.tharunbirla.librecuts.ai.provider.AiProviderFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Reusable Material3 configuration dialogs for ANY BYOK AI provider
 * (Gemini, OpenAI, Claude, OpenRouter, NVIDIA NIM, Groq, Custom OpenAI-Compatible),
 * Transcription / Captions Engine (Auto, Groq Whisper, OpenAI Whisper, Gemini Audio, Custom),
 * and Studio Audio Enhancer (Cleanvoice / Custom GPU).
 */
object AiSettingsDialogHelper {

    fun showAiProviderPickerDialog(
        context: Context,
        scope: CoroutineScope,
        configStore: AiConfigStore,
        onUpdated: () -> Unit = {}
    ) {
        val presets = AiProviderPreset.entries.toTypedArray()
        val labels = presets.map { it.displayName }.toTypedArray()
        val currentIdx = presets.indexOf(configStore.aiProviderPreset).coerceAtLeast(0)

        MaterialAlertDialogBuilder(context)
            .setTitle("AI Provider")
            .setSingleChoiceItems(labels, currentIdx) { dialog, which ->
                dialog.dismiss()
                val chosen = presets[which]
                val switchedProvider = chosen != configStore.aiProviderPreset
                configStore.aiProviderPreset = chosen
                if (switchedProvider) {
                    configStore.aiBaseUrl = chosen.defaultBaseUrl
                    configStore.aiModel = chosen.defaultModel
                }
                showAiCredentialsDialog(context, scope, configStore, chosen, onUpdated)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    fun showAiCredentialsDialog(
        context: Context,
        scope: CoroutineScope,
        configStore: AiConfigStore,
        preset: AiProviderPreset = configStore.aiProviderPreset,
        onUpdated: () -> Unit = {}
    ) {
        val container = createDialogColumn(context)

        val tvInfo = TextView(context).apply {
            val hintNote = when {
                preset.supportsNativeAudio -> "Supports both AI editing and direct audio transcription/captions."
                preset.supportsWhisperEndpoint -> "Supports AI editing and Whisper audio transcription/captions."
                else -> "Great for AI editing & prompts. Set a Transcription Engine (e.g. Groq Whisper or Gemini) for audio & captions."
            }
            text = hintNote
            textSize = 12f
            setPadding(0, 0, 0, dp(context, 10))
        }

        val urlInput = EditText(context).apply {
            hint = "Base URL"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setText(configStore.aiBaseUrl)
        }

        val modelHint = if (preset.suggestedModels.isNotEmpty()) {
            "Model (e.g. ${preset.suggestedModels.joinToString(", ")})"
        } else {
            "Model ID"
        }
        val modelInput = EditText(context).apply {
            hint = modelHint
            inputType = InputType.TYPE_CLASS_TEXT
            setText(configStore.aiModel)
        }

        val keyInput = EditText(context).apply {
            hint = if (preset == AiProviderPreset.CUSTOM) "API Key (optional for local Ollama)" else "${preset.displayName} API Key"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(configStore.aiApiKey)
            setSelection(text.length)
        }

        container.addView(tvInfo)
        container.addView(urlInput)
        container.addView(modelInput)
        container.addView(keyInput)

        fun persistFields() {
            configStore.aiProviderPreset = preset
            configStore.aiBaseUrl = urlInput.text.toString().trim().ifBlank { preset.defaultBaseUrl }
            configStore.aiModel = modelInput.text.toString().trim().ifBlank { preset.defaultModel }
            configStore.aiApiKey = keyInput.text.toString().trim()
            onUpdated()
        }

        MaterialAlertDialogBuilder(context)
            .setTitle(preset.displayName)
            .setView(container)
            .setPositiveButton("Save") { _, _ ->
                persistFields()
                Toast.makeText(context, "${preset.displayName} saved", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("Test") { _, _ ->
                persistFields()
                Toast.makeText(context, "Testing ${preset.displayName}…", Toast.LENGTH_SHORT).show()
                scope.launch {
                    val res = AiProviderFactory.create(configStore).testConnection()
                    withContext(Dispatchers.Main) {
                        Toast.makeText(
                            context,
                            res.fold(onSuccess = { "Success: $it" }, onFailure = { it.message ?: "Test failed" }),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    fun showSttProviderDialog(
        context: Context,
        configStore: AiConfigStore,
        onUpdated: () -> Unit = {}
    ) {
        val presets = SttProviderPreset.entries.toTypedArray()
        val labels = presets.map { it.displayName }.toTypedArray()
        val currentIdx = presets.indexOf(configStore.sttProviderPreset).coerceAtLeast(0)

        MaterialAlertDialogBuilder(context)
            .setTitle("Transcription / Captions Engine")
            .setSingleChoiceItems(labels, currentIdx) { dialog, which ->
                dialog.dismiss()
                val chosen = presets[which]
                val switched = chosen != configStore.sttProviderPreset
                configStore.sttProviderPreset = chosen
                if (chosen == SttProviderPreset.AUTO) {
                    onUpdated()
                    Toast.makeText(context, "Using primary AI provider for transcription", Toast.LENGTH_SHORT).show()
                } else {
                    if (switched) {
                        configStore.sttBaseUrl = chosen.defaultBaseUrl
                        configStore.sttModel = chosen.defaultModel
                    }
                    showSttCredentialsDialog(context, configStore, chosen, onUpdated)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showSttCredentialsDialog(
        context: Context,
        configStore: AiConfigStore,
        preset: SttProviderPreset,
        onUpdated: () -> Unit
    ) {
        val container = createDialogColumn(context)
        val urlInput = EditText(context).apply {
            hint = "Endpoint Base URL"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setText(configStore.sttBaseUrl)
        }
        val modelInput = EditText(context).apply {
            hint = "Model (e.g. ${preset.defaultModel})"
            setText(configStore.sttModel)
        }
        val keyInput = EditText(context).apply {
            hint = "API Key (leave blank to reuse primary key)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(configStore.sttApiKey)
            setSelection(text.length)
        }
        container.addView(urlInput)
        container.addView(modelInput)
        container.addView(keyInput)

        MaterialAlertDialogBuilder(context)
            .setTitle(preset.displayName)
            .setView(container)
            .setPositiveButton("Save") { _, _ ->
                configStore.sttProviderPreset = preset
                configStore.sttBaseUrl = urlInput.text.toString().trim().ifBlank { preset.defaultBaseUrl }
                configStore.sttModel = modelInput.text.toString().trim().ifBlank { preset.defaultModel }
                configStore.sttApiKey = keyInput.text.toString().trim()
                onUpdated()
                Toast.makeText(context, "${preset.displayName} saved", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    fun showStudioEnhancerDialog(
        context: Context,
        scope: CoroutineScope,
        configStore: AiConfigStore,
        onUpdated: () -> Unit = {}
    ) {
        val providers = arrayOf(
            "Cleanvoice Studio Sound API (BYOK)",
            "Custom GPU Endpoint (Resemble Enhance / ClearerVoice)"
        )
        val currentIdx = if (configStore.audioEnhancerProvider == AiConfigStore.PROVIDER_CUSTOM_GPU) 1 else 0

        MaterialAlertDialogBuilder(context)
            .setTitle("Studio Audio Enhancer")
            .setSingleChoiceItems(providers, currentIdx) { dialog, which ->
                dialog.dismiss()
                if (which == 0) {
                    configStore.audioEnhancerProvider = AiConfigStore.PROVIDER_CLEANVOICE
                    showCleanvoiceKeyDialog(context, scope, configStore, onUpdated)
                } else {
                    configStore.audioEnhancerProvider = AiConfigStore.PROVIDER_CUSTOM_GPU
                    showCustomEnhancerDialog(context, scope, configStore, onUpdated)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showCleanvoiceKeyDialog(
        context: Context,
        scope: CoroutineScope,
        configStore: AiConfigStore,
        onUpdated: () -> Unit
    ) {
        val container = createDialogColumn(context)
        val input = EditText(context).apply {
            hint = "Cleanvoice API Key"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(configStore.cleanvoiceApiKey)
            setSelection(text.length)
        }
        container.addView(input)

        MaterialAlertDialogBuilder(context)
            .setTitle("Cleanvoice Studio Sound")
            .setView(container)
            .setPositiveButton("Save") { _, _ ->
                configStore.cleanvoiceApiKey = input.text.toString().trim()
                onUpdated()
                Toast.makeText(context, "Cleanvoice key saved", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("Test") { _, _ ->
                configStore.cleanvoiceApiKey = input.text.toString().trim()
                onUpdated()
                scope.launch {
                    val res = CleanvoiceAudioEnhancer(configStore).testConnection()
                    withContext(Dispatchers.Main) {
                        Toast.makeText(
                            context,
                            res.fold(onSuccess = { it }, onFailure = { it.message ?: "Test failed" }),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showCustomEnhancerDialog(
        context: Context,
        scope: CoroutineScope,
        configStore: AiConfigStore,
        onUpdated: () -> Unit
    ) {
        val container = createDialogColumn(context)
        val urlInput = EditText(context).apply {
            hint = "https://your-gpu-host/enhance"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setText(configStore.customEnhancerUrl)
        }
        val tokenInput = EditText(context).apply {
            hint = "Optional Bearer Token"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(configStore.customEnhancerToken)
        }
        container.addView(urlInput)
        container.addView(tokenInput)

        MaterialAlertDialogBuilder(context)
            .setTitle("Custom GPU Audio Enhancer")
            .setView(container)
            .setPositiveButton("Save") { _, _ ->
                configStore.customEnhancerUrl = urlInput.text.toString().trim()
                configStore.customEnhancerToken = tokenInput.text.toString().trim()
                onUpdated()
            }
            .setNeutralButton("Test") { _, _ ->
                configStore.customEnhancerUrl = urlInput.text.toString().trim()
                configStore.customEnhancerToken = tokenInput.text.toString().trim()
                onUpdated()
                scope.launch {
                    val res = CustomEndpointAudioEnhancer(configStore).testConnection()
                    withContext(Dispatchers.Main) {
                        Toast.makeText(
                            context,
                            res.fold(onSuccess = { it }, onFailure = { it.message ?: "Test failed" }),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    fun ensureCloudConsent(
        context: Context,
        configStore: AiConfigStore,
        serviceLabel: String,
        onAccepted: () -> Unit
    ) {
        if (configStore.hasAcceptedCloudDisclosure) {
            onAccepted()
            return
        }
        MaterialAlertDialogBuilder(context)
            .setTitle("Cloud AI Privacy Notice")
            .setMessage(
                "Using $serviceLabel sends only your extracted audio/transcript to the API endpoint you configured using your own key. Offline silence cutting stays 100% local.\n\nContinue?"
            )
            .setPositiveButton("Continue") { _, _ ->
                configStore.hasAcceptedCloudDisclosure = true
                onAccepted()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun createDialogColumn(context: Context): LinearLayout {
        val padH = dp(context, 24)
        val padV = dp(context, 12)
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padH, padV, padH, padV)
        }
    }

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()
}
