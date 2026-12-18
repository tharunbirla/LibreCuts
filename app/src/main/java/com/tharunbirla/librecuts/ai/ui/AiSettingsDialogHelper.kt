package com.tharunbirla.librecuts.ai.ui

import android.content.Context
import android.text.InputType
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.tharunbirla.librecuts.ai.audio.CleanvoiceAudioEnhancer
import com.tharunbirla.librecuts.ai.audio.CustomEndpointAudioEnhancer
import com.tharunbirla.librecuts.ai.config.AiConfigStore
import com.tharunbirla.librecuts.ai.config.AiProviderPreset
import com.tharunbirla.librecuts.ai.config.AiWireProtocol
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
        val isSameProvider = preset == configStore.aiProviderPreset
        val container = createDialogColumn(context)

        val tvInfo = TextView(context).apply {
            val hintNote = when {
                preset.supportsNativeAudio -> "Supports AI editing, Gemini Transcribe 1 word sync, and direct audio."
                preset.supportsWhisperEndpoint -> "Supports AI editing and Whisper word-level captions."
                else -> "Great for AI editing & prompts. Pick Groq Whisper or Gemini Transcribe 1 under Transcription Engine for word-synced captions."
            }
            text = hintNote
            textSize = 12f
            setPadding(0, 0, 0, dp(context, 10))
        }

        val urlInput = EditText(context).apply {
            hint = "Base URL"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setText(if (isSameProvider) configStore.aiBaseUrl else preset.defaultBaseUrl)
        }

        val modelRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val modelInput = EditText(context).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            hint = "Model ID"
            inputType = InputType.TYPE_CLASS_TEXT
            setText(if (isSameProvider) configStore.aiModel else preset.defaultModel)
        }
        val keyInput = EditText(context).apply {
            hint = if (preset == AiProviderPreset.CUSTOM) "API Key (optional for local Ollama)" else "${preset.displayName} API Key"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(if (isSameProvider) configStore.aiApiKey else "")
            setSelection(text.length)
        }

        val btnFetchModels = Button(context).apply {
            text = "Fetch"
            isAllCaps = false
            setOnClickListener {
                val baseUrl = urlInput.text.toString().trim().ifBlank { preset.defaultBaseUrl }
                val apiKey = keyInput.text.toString().trim()
                Toast.makeText(context, "Fetching live models…", Toast.LENGTH_SHORT).show()
                scope.launch {
                    val res = AiProviderFactory.fetchLiveModels(
                        configStore = configStore,
                        protocol = preset.protocol,
                        baseUrl = baseUrl,
                        apiKey = apiKey,
                        whisperOnly = false
                    )
                    withContext(Dispatchers.Main) {
                        res.fold(
                            onSuccess = { models ->
                                if (models.isEmpty()) {
                                    Toast.makeText(context, "No models returned by endpoint", Toast.LENGTH_LONG).show()
                                } else {
                                    showModelSelectionList(context, "${preset.displayName} Models", models) { picked ->
                                        modelInput.setText(picked)
                                        modelInput.setSelection(picked.length)
                                    }
                                }
                            },
                            onFailure = { err ->
                                Toast.makeText(context, err.message ?: "Failed to fetch models", Toast.LENGTH_LONG).show()
                            }
                        )
                    }
                }
            }
        }
        modelRow.addView(modelInput)
        modelRow.addView(btnFetchModels)

        container.addView(tvInfo)
        container.addView(urlInput)
        container.addView(keyInput)
        container.addView(modelRow)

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
        scope: CoroutineScope,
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
                if (chosen == SttProviderPreset.AUTO) {
                    configStore.sttProviderPreset = chosen
                    onUpdated()
                    Toast.makeText(context, "Using primary AI provider for transcription", Toast.LENGTH_SHORT).show()
                } else {
                    showSttCredentialsDialog(context, scope, configStore, chosen, onUpdated)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showSttCredentialsDialog(
        context: Context,
        scope: CoroutineScope,
        configStore: AiConfigStore,
        preset: SttProviderPreset,
        onUpdated: () -> Unit
    ) {
        val isSameStt = preset == configStore.sttProviderPreset
        val canReusePrimary = AiProviderFactory.canReusePrimaryKeyForStt(configStore.aiProviderPreset, preset)
        val container = createDialogColumn(context)

        val urlInput = EditText(context).apply {
            hint = "Endpoint Base URL"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setText(if (isSameStt) configStore.sttBaseUrl else preset.defaultBaseUrl)
        }

        val keyInput = EditText(context).apply {
            hint = when {
                canReusePrimary -> "API Key (leave blank to reuse ${configStore.aiProviderPreset.displayName} key)"
                preset == SttProviderPreset.GROQ_WHISPER -> "Groq API Key (gsk_...)"
                preset == SttProviderPreset.OPENAI_WHISPER -> "OpenAI API Key (sk-...)"
                preset == SttProviderPreset.GEMINI_TRANSCRIBE || preset == SttProviderPreset.GEMINI_AUDIO -> "Gemini API Key (AIza...)"
                else -> "API Key (optional for local Whisper)"
            }
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(if (isSameStt) configStore.sttApiKey else "")
            setSelection(text.length)
        }

        val modelRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val modelInput = EditText(context).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            hint = "Model (e.g. ${preset.defaultModel})"
            setText(if (isSameStt) configStore.sttModel else preset.defaultModel)
        }
        val btnFetchSttModels = Button(context).apply {
            text = "Fetch"
            isAllCaps = false
            setOnClickListener {
                val baseUrl = urlInput.text.toString().trim().ifBlank { preset.defaultBaseUrl }
                val effectiveKey = keyInput.text.toString().trim().ifBlank {
                    if (canReusePrimary) configStore.aiApiKey else ""
                }
                val isGeminiStt = preset == SttProviderPreset.GEMINI_TRANSCRIBE || preset == SttProviderPreset.GEMINI_AUDIO
                val protocol = if (isGeminiStt) AiWireProtocol.GEMINI else AiWireProtocol.OPENAI_COMPATIBLE
                Toast.makeText(context, "Fetching models…", Toast.LENGTH_SHORT).show()
                scope.launch {
                    val res = AiProviderFactory.fetchLiveModels(
                        configStore = configStore,
                        protocol = protocol,
                        baseUrl = baseUrl,
                        apiKey = effectiveKey,
                        whisperOnly = !isGeminiStt,
                        transcribePreferred = isGeminiStt
                    )
                    withContext(Dispatchers.Main) {
                        res.fold(
                            onSuccess = { models ->
                                if (models.isEmpty()) {
                                    Toast.makeText(context, "No transcription models listed", Toast.LENGTH_LONG).show()
                                } else {
                                    showModelSelectionList(context, "${preset.displayName} Models", models) { picked ->
                                        modelInput.setText(picked)
                                        modelInput.setSelection(picked.length)
                                    }
                                }
                            },
                            onFailure = { err ->
                                Toast.makeText(context, err.message ?: "Failed to fetch models", Toast.LENGTH_LONG).show()
                            }
                        )
                    }
                }
            }
        }
        modelRow.addView(modelInput)
        modelRow.addView(btnFetchSttModels)

        container.addView(urlInput)
        container.addView(keyInput)
        container.addView(modelRow)

        fun persistStt() {
            configStore.sttProviderPreset = preset
            configStore.sttBaseUrl = urlInput.text.toString().trim().ifBlank { preset.defaultBaseUrl }
            configStore.sttModel = modelInput.text.toString().trim().ifBlank { preset.defaultModel }
            configStore.sttApiKey = keyInput.text.toString().trim()
            onUpdated()
        }

        MaterialAlertDialogBuilder(context)
            .setTitle(preset.displayName)
            .setView(container)
            .setPositiveButton("Save") { _, _ ->
                persistStt()
                Toast.makeText(context, "${preset.displayName} saved", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("Test") { _, _ ->
                persistStt()
                val base = configStore.sttBaseUrl
                val model = configStore.sttModel
                val explicitKey = configStore.sttApiKey
                Toast.makeText(context, "Testing ${preset.displayName}…", Toast.LENGTH_SHORT).show()
                scope.launch {
                    val res = AiProviderFactory.testSttConnection(
                        configStore = configStore,
                        preset = preset,
                        baseUrl = base,
                        model = model,
                        explicitApiKey = explicitKey
                    )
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

    private fun showModelSelectionList(
        context: Context,
        title: String,
        models: List<String>,
        onSelected: (String) -> Unit
    ) {
        val arr = models.toTypedArray()
        MaterialAlertDialogBuilder(context)
            .setTitle(title)
            .setItems(arr) { _, which -> onSelected(arr[which]) }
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
