package com.tharunbirla.librecuts.ai.controller

import android.content.Context
import android.net.Uri
import android.widget.Toast
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.tharunbirla.librecuts.ai.audio.AudioEnhancementProvider
import com.tharunbirla.librecuts.ai.audio.CleanvoiceAudioEnhancer
import com.tharunbirla.librecuts.ai.audio.CustomEndpointAudioEnhancer
import com.tharunbirla.librecuts.ai.audio.StudioAudioExtractor
import com.tharunbirla.librecuts.ai.config.AiConfigStore
import com.tharunbirla.librecuts.ai.ui.AiSettingsDialogHelper
import com.tharunbirla.librecuts.models.EditOperation
import com.tharunbirla.librecuts.viewmodels.VideoEditingViewModel
import com.tharunbirla.librecuts.viewmodels.setEnhancedAudio
import com.tharunbirla.librecuts.viewmodels.toggleEnhancedAudio
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Handles Studio Audio Enhancement (Cleanvoice Studio Sound / Custom GPU) from the Audio section.
 * Keeps audio 1:1 duration-locked with the source video so all timeline cuts stay lip-synced.
 */
class StudioAudioController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val viewModel: VideoEditingViewModel,
    private val onLoadingStateChanged: (visible: Boolean, title: String, subtitle: String?) -> Unit
) {
    private val configStore = AiConfigStore(context)
    private var activeJob: Job? = null

    fun cancel() {
        activeJob?.cancel()
        activeJob = null
        onLoadingStateChanged(false, "", null)
    }

    fun getCurrentEnhancement(): EditOperation.EnhancedAudio? {
        val project = viewModel.project.value ?: return null
        return project.operations
            .filterIsInstance<EditOperation.EnhancedAudio>()
            .lastOrNull { it.sourceUri == project.sourceUri }
    }

    /**
     * Entry point from Audio section: if already enhanced, lets user toggle Studio ON/OFF or re-process;
     * otherwise immediately starts Studio Audio Enhancement.
     */
    fun openEnhanceAudioFlow() {
        val project = viewModel.project.value ?: return
        val existing = getCurrentEnhancement()
        if (existing != null) {
            val toggleLabel = if (existing.isEnabled) "Switch to Original Audio" else "Enable Studio Sound"
            MaterialAlertDialogBuilder(context)
                .setTitle("Studio Audio")
                .setItems(arrayOf(toggleLabel, "Re-process Studio Audio")) { _, which ->
                    when (which) {
                        0 -> {
                            viewModel.toggleEnhancedAudio(project.sourceUri, !existing.isEnabled)
                            Toast.makeText(
                                context,
                                if (!existing.isEnabled) "Studio Sound ON" else "Original Audio",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                        1 -> runEnhancement()
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
        } else {
            runEnhancement()
        }
    }

    fun runEnhancement() {
        val project = viewModel.project.value ?: return
        if (!configStore.hasAudioEnhancerConfigured()) {
            Toast.makeText(context, "Configure Cleanvoice / Studio Audio API key in App Settings", Toast.LENGTH_LONG).show()
            return
        }

        val provider: AudioEnhancementProvider =
            if (configStore.audioEnhancerProvider == AiConfigStore.PROVIDER_CUSTOM_GPU) {
                CustomEndpointAudioEnhancer(configStore)
            } else {
                CleanvoiceAudioEnhancer(configStore)
            }

        AiSettingsDialogHelper.ensureCloudConsent(context, configStore, provider.displayName) {
            cancel()
            activeJob = scope.launch {
                var srcAudioFile: java.io.File? = null
                try {
                    withContext(Dispatchers.Main) {
                        onLoadingStateChanged(true, "Enhancing audio…", "Extracting 48kHz audio")
                    }
                    srcAudioFile = StudioAudioExtractor.extractSourceAudio(context, project.sourceUri).getOrElse { err ->
                        withContext(Dispatchers.Main) {
                            Toast.makeText(context, err.message ?: "Failed to extract audio", Toast.LENGTH_LONG).show()
                        }
                        return@launch
                    }

                    val outFile = StudioAudioExtractor.createPersistentEnhancedFile(context, provider.providerId)
                    val res = provider.enhanceAudio(srcAudioFile, outFile) { stage, pct ->
                        scope.launch(Dispatchers.Main) {
                            onLoadingStateChanged(true, "Enhancing audio…", "$stage ($pct%)")
                        }
                    }

                    withContext(Dispatchers.Main) {
                        res.fold(
                            onSuccess = { file ->
                                viewModel.setEnhancedAudio(
                                    sourceUri = project.sourceUri,
                                    enhancedAudioUri = Uri.fromFile(file),
                                    providerName = provider.providerId,
                                    wetDryMix = 1.0f
                                )
                                Toast.makeText(context, "Studio Audio applied", Toast.LENGTH_SHORT).show()
                            },
                            onFailure = { err ->
                                Toast.makeText(context, err.message ?: "Audio enhancement failed", Toast.LENGTH_LONG).show()
                            }
                        )
                    }
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    throw ce
                } catch (e: Throwable) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(context, e.message ?: "Audio enhancement failed", Toast.LENGTH_LONG).show()
                    }
                } finally {
                    srcAudioFile?.let { if (it.exists()) it.delete() }
                    withContext(Dispatchers.Main) { onLoadingStateChanged(false, "", null) }
                }
            }
        }
    }
}
