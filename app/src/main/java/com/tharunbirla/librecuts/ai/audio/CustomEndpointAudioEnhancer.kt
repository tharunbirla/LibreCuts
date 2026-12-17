package com.tharunbirla.librecuts.ai.audio

import com.google.gson.JsonParser
import com.tharunbirla.librecuts.ai.config.AiConfigStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

/**
 * Pluggable Custom GPU Audio Enhancement client for self-hosted open-source restoration models
 * (e.g., Resemble Enhance or ClearerVoice-Studio / MossFormer2 on Modal, Replicate proxy, or own GPU box).
 *
 * Contract:
 * - POST multipart form field `audio` to [AiConfigStore.customEnhancerUrl] (with optional Bearer token).
 * - Response is either raw audio bytes (audio/ * or application/octet-stream) OR JSON `{ "download_url": "..." }`.
 */
class CustomEndpointAudioEnhancer(
    private val configStore: AiConfigStore,
    private val httpClient: OkHttpClient = defaultClient()
) : AudioEnhancementProvider {

    override val providerId: String = AiConfigStore.PROVIDER_CUSTOM_GPU
    override val displayName: String = "Custom GPU Enhancer"

    override suspend fun testConnection(): Result<String> = withContext(Dispatchers.IO) {
        val endpoint = configStore.customEnhancerUrl
        if (endpoint.isBlank()) {
            return@withContext Result.failure(IllegalStateException("Custom enhancer URL is not configured."))
        }
        try {
            val reqBuilder = Request.Builder().url(endpoint).head()
            if (configStore.customEnhancerToken.isNotBlank()) {
                reqBuilder.header("Authorization", "Bearer ${configStore.customEnhancerToken}")
            }
            httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                if (resp.code < 500) {
                    Result.success("Endpoint reachable (HTTP ${resp.code})")
                } else {
                    Result.failure(IllegalStateException("Server error (HTTP ${resp.code})"))
                }
            }
        } catch (e: Exception) {
            Result.failure(IllegalStateException("Could not reach custom enhancer: ${e.message}", e))
        }
    }

    override suspend fun enhanceAudio(
        inputAudioFile: File,
        outputAudioFile: File,
        onProgress: (stage: String, percent: Int) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        val endpoint = configStore.customEnhancerUrl
        if (endpoint.isBlank()) {
            return@withContext Result.failure(IllegalStateException("Custom enhancer URL is not configured."))
        }

        try {
            onProgress("Uploading audio to custom GPU enhancer…", 20)
            val multipart = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart(
                    "audio",
                    inputAudioFile.name,
                    inputAudioFile.asRequestBody("audio/mp4".toMediaType())
                )
                .build()

            val reqBuilder = Request.Builder().url(endpoint).post(multipart)
            if (configStore.customEnhancerToken.isNotBlank()) {
                reqBuilder.header("Authorization", "Bearer ${configStore.customEnhancerToken}")
            }

            onProgress("Running cloud GPU studio restoration…", 55)
            httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext Result.failure(
                        IllegalStateException("Custom enhancer failed (HTTP ${resp.code}): ${resp.body?.string().orEmpty()}")
                    )
                }

                val contentType = resp.header("Content-Type").orEmpty()
                outputAudioFile.parentFile?.mkdirs()

                if (contentType.contains("application/json", ignoreCase = true)) {
                    val json = resp.body?.string().orEmpty()
                    val obj = JsonParser.parseString(json).asJsonObject
                    val url = obj.get("download_url")?.asString ?: obj.get("audio_url")?.asString
                        ?: return@withContext Result.failure(IllegalStateException("Missing download_url in enhancer response"))
                    onProgress("Downloading enhanced audio…", 85)
                    val dlReq = Request.Builder().url(url).get().build()
                    httpClient.newCall(dlReq).execute().use { dlResp ->
                        if (!dlResp.isSuccessful) {
                            return@withContext Result.failure(IllegalStateException("Failed to download enhanced audio (HTTP ${dlResp.code})"))
                        }
                        dlResp.body?.byteStream()?.use { input ->
                            FileOutputStream(outputAudioFile).use { output -> input.copyTo(output) }
                        } ?: return@withContext Result.failure(IllegalStateException("Empty enhanced audio download"))
                    }
                } else {
                    onProgress("Saving enhanced audio…", 85)
                    resp.body?.byteStream()?.use { input ->
                        FileOutputStream(outputAudioFile).use { output -> input.copyTo(output) }
                    } ?: return@withContext Result.failure(IllegalStateException("Empty enhanced audio response"))
                }
            }

            onProgress("Studio Sound ready", 100)
            Result.success(outputAudioFile)
        } catch (e: Exception) {
            Result.failure(IllegalStateException("Custom enhancer error: ${e.message}", e))
        }
    }

    companion object {
        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(300, TimeUnit.SECONDS)
            .writeTimeout(180, TimeUnit.SECONDS)
            .build()
    }
}
