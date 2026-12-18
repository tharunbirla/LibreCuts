package com.tharunbirla.librecuts.ai.audio

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.tharunbirla.librecuts.ai.config.AiConfigStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.FileOutputStream
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Cleanvoice REST API v2 client (`https://api.cleanvoice.ai/v2`) for Studio Sound enhancement.
 * Strictly disables cutting flags (fillers/silences/stuttering = false) so the returned studio audio
 * stays 1:1 duration-locked with the source video for non-destructive timeline editing.
 */
class CleanvoiceAudioEnhancer(
    private val configStore: AiConfigStore,
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val httpClient: OkHttpClient = defaultClient()
) : AudioEnhancementProvider {

    override val providerId: String = AiConfigStore.PROVIDER_CLEANVOICE
    override val displayName: String = "Cleanvoice Studio Sound"

    override suspend fun testConnection(): Result<String> = withContext(Dispatchers.IO) {
        val apiKey = configStore.cleanvoiceApiKey
        if (apiKey.isBlank()) {
            return@withContext Result.failure(IllegalStateException("Cleanvoice API key is not configured."))
        }
        try {
            val req = Request.Builder()
                .url("$baseUrl/account")
                .header("X-API-Key", apiKey)
                .get()
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    Result.success("Connected to Cleanvoice API")
                } else {
                    Result.failure(IllegalStateException("Cleanvoice auth failed (HTTP ${resp.code})"))
                }
            }
        } catch (e: Exception) {
            Result.failure(IllegalStateException("Cleanvoice connection error: ${e.message}", e))
        }
    }

    override suspend fun enhanceAudio(
        inputAudioFile: File,
        outputAudioFile: File,
        onProgress: (stage: String, percent: Int) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        val apiKey = configStore.cleanvoiceApiKey
        if (apiKey.isBlank()) {
            return@withContext Result.failure(IllegalStateException("Cleanvoice API key is not configured."))
        }

        try {
            // Step 1: Request signed upload URL
            onProgress("Requesting Cleanvoice upload slot…", 10)
            val encodedName = URLEncoder.encode(inputAudioFile.name, "UTF-8")
            val uploadSlotReq = Request.Builder()
                .url("$baseUrl/upload?filename=$encodedName")
                .header("X-API-Key", apiKey)
                .post("".toRequestBody(null))
                .build()

            val signedUrl = httpClient.newCall(uploadSlotReq).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return@withContext Result.failure(IllegalStateException("Cleanvoice upload init failed (HTTP ${resp.code}): $body"))
                }
                parseSignedUrl(body)
                    ?: return@withContext Result.failure(IllegalStateException("Missing signedUrl in Cleanvoice response"))
            }

            // Step 2: PUT binary audio to signed URL
            onProgress("Uploading audio to Cleanvoice…", 25)
            val putReq = Request.Builder()
                .url(signedUrl)
                .put(inputAudioFile.asRequestBody("audio/mp4".toMediaType()))
                .build()
            httpClient.newCall(putReq).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext Result.failure(IllegalStateException("Cleanvoice audio upload failed (HTTP ${resp.code})"))
                }
            }

            // Step 3: Start Studio Sound job (strictly NO cuts so 1:1 lip sync is preserved)
            onProgress("Starting Studio Sound enhancement…", 40)
            val fileUrlForEdit = signedUrl.substringBefore("?")
            val editPayload = buildStudioSoundRequestJson(fileUrlForEdit)
            val createEditReq = Request.Builder()
                .url("$baseUrl/edits")
                .header("X-API-Key", apiKey)
                .post(editPayload.toRequestBody(JSON_MEDIA_TYPE))
                .build()

            val editId = httpClient.newCall(createEditReq).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return@withContext Result.failure(IllegalStateException("Cleanvoice edit start failed (HTTP ${resp.code}): $body"))
                }
                parseEditId(body)
                    ?: return@withContext Result.failure(IllegalStateException("Missing edit id in Cleanvoice response"))
            }

            // Step 4: Poll GET /v2/edits/{id} until SUCCESS or FAILURE
            var downloadUrl: String? = null
            var pollAttempt = 0
            while (pollAttempt < MAX_POLL_ATTEMPTS) {
                pollAttempt++
                val pollReq = Request.Builder()
                    .url("$baseUrl/edits/$editId")
                    .header("X-API-Key", apiKey)
                    .get()
                    .build()

                val statusResult = httpClient.newCall(pollReq).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        return@withContext Result.failure(IllegalStateException("Cleanvoice status check failed (HTTP ${resp.code})"))
                    }
                    parsePollStatus(body)
                }

                when (statusResult) {
                    is PollStatus.Completed -> {
                        downloadUrl = statusResult.downloadUrl
                        break
                    }
                    is PollStatus.Failed -> {
                        return@withContext Result.failure(IllegalStateException("Cleanvoice processing failed: ${statusResult.message}"))
                    }
                    is PollStatus.InProgress -> {
                        val pct = (45 + (statusResult.progressPercent * 0.4).toInt()).coerceIn(45, 85)
                        onProgress("Cleanvoice Studio Sound processing (${statusResult.stage})…", pct)
                        delay(POLL_INTERVAL_MS)
                    }
                }
            }

            val finalUrl = downloadUrl
                ?: return@withContext Result.failure(IllegalStateException("Cleanvoice Studio Sound timed out waiting for completion."))

            // Step 5: Download enhanced audio
            onProgress("Downloading studio-enhanced audio…", 90)
            val downloadReq = Request.Builder().url(finalUrl).get().build()
            httpClient.newCall(downloadReq).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext Result.failure(IllegalStateException("Failed to download enhanced audio (HTTP ${resp.code})"))
                }
                val stream = resp.body?.byteStream()
                    ?: return@withContext Result.failure(IllegalStateException("Empty enhanced audio response body"))
                outputAudioFile.parentFile?.mkdirs()
                stream.use { input ->
                    FileOutputStream(outputAudioFile).use { output ->
                        input.copyTo(output)
                    }
                }
            }

            onProgress("Studio Sound ready", 100)
            Result.success(outputAudioFile)
        } catch (e: Exception) {
            Result.failure(IllegalStateException("Cleanvoice Studio Sound error: ${e.message}", e))
        }
    }

    sealed class PollStatus {
        data class InProgress(val stage: String, val progressPercent: Int) : PollStatus()
        data class Completed(val downloadUrl: String) : PollStatus()
        data class Failed(val message: String) : PollStatus()
    }

    companion object {
        const val DEFAULT_BASE_URL = "https://api.cleanvoice.ai/v2"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private const val POLL_INTERVAL_MS = 3500L
        private const val MAX_POLL_ATTEMPTS = 120 // up to ~7 minutes

        fun buildStudioSoundRequestJson(fileUrl: String): String {
            return JsonObject().apply {
                add("input", JsonObject().apply {
                    add("files", JsonArray().apply { add(fileUrl) })
                    add("config", JsonObject().apply {
                        addProperty("studio_sound", true)
                        addProperty("remove_noise", true)
                        addProperty("normalize", true)
                        addProperty("fillers", false)
                        addProperty("long_silences", false)
                        addProperty("stuttering", false)
                        addProperty("mouth_sounds", false)
                    })
                })
            }.toString()
        }

        fun parseSignedUrl(jsonBody: String): String? {
            return try {
                val obj = JsonParser.parseString(jsonBody).asJsonObject
                obj.get("signedUrl")?.asString
                    ?: obj.get("signed_url")?.asString
                    ?: obj.get("url")?.asString
            } catch (_: Exception) {
                null
            }
        }

        fun parseEditId(jsonBody: String): String? {
            return try {
                val obj = JsonParser.parseString(jsonBody).asJsonObject
                obj.get("id")?.asString ?: obj.get("edit_id")?.asString
            } catch (_: Exception) {
                null
            }
        }

        fun parsePollStatus(jsonBody: String): PollStatus {
            return try {
                val obj = JsonParser.parseString(jsonBody).asJsonObject
                val status = obj.get("status")?.asString?.uppercase().orEmpty()
                when (status) {
                    "SUCCESS", "COMPLETED", "DONE" -> {
                        val resultObj = obj.getAsJsonObject("result")
                        val url = resultObj?.get("download_url")?.asString
                            ?: resultObj?.get("audio_url")?.asString
                            ?: obj.get("download_url")?.asString
                        if (!url.isNullOrBlank()) {
                            PollStatus.Completed(url)
                        } else {
                            PollStatus.Failed("Completed without download_url")
                        }
                    }
                    "FAILURE", "FAILED", "ERROR" -> {
                        val err = obj.get("error")?.asString ?: obj.get("message")?.asString ?: "Unknown error"
                        PollStatus.Failed(err)
                    }
                    else -> {
                        val task = obj.getAsJsonObject("task_info")
                        val stage = task?.get("state")?.asString ?: status.ifBlank { "QUEUED" }
                        val done = task?.get("done")?.asInt ?: 0
                        val total = (task?.get("total")?.asInt ?: 100).coerceAtLeast(1)
                        val pct = ((done * 100) / total).coerceIn(0, 100)
                        PollStatus.InProgress(stage, pct)
                    }
                }
            } catch (e: Exception) {
                PollStatus.Failed("Malformed status JSON: ${e.message}")
            }
        }

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(180, TimeUnit.SECONDS)
            .build()
    }
}
