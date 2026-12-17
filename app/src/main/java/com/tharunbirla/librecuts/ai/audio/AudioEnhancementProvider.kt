package com.tharunbirla.librecuts.ai.audio

import android.content.Context
import android.net.Uri
import com.antonkarpenko.ffmpegkit.FFmpegKit
import com.antonkarpenko.ffmpegkit.FFmpegKitConfig
import com.antonkarpenko.ffmpegkit.ReturnCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Pluggable interface for Cloud Studio Audio Enhancement (Cleanvoice Studio Sound,
 * self-hosted Resemble Enhance / ClearerVoice-Studio GPU endpoints, etc.).
 * Implementations MUST preserve exact 1:1 duration with the input audio so
 * timeline cuts, splits, and trim handles remain frame-accurate and lip-synced.
 */
interface AudioEnhancementProvider {
    val providerId: String
    val displayName: String

    suspend fun testConnection(): Result<String>

    suspend fun enhanceAudio(
        inputAudioFile: File,
        outputAudioFile: File,
        onProgress: (stage: String, percent: Int) -> Unit = { _, _ -> }
    ): Result<File>
}

object StudioAudioExtractor {
    /**
     * Extracts full-quality 48kHz stereo M4A/AAC (256kbps) audio from the source video
     * while preserving exact duration (1:1 aligned with video frames).
     */
    suspend fun extractSourceAudio(
        context: Context,
        sourceUri: Uri
    ): Result<File> = withContext(Dispatchers.IO) {
        val outFile = File(context.cacheDir, "studio_src_audio_${System.currentTimeMillis()}.m4a")
        try {
            val inputPath = if (sourceUri.scheme == "content") {
                FFmpegKitConfig.getSafParameterForRead(context, sourceUri)
            } else {
                sourceUri.path ?: sourceUri.toString()
            }
            val cmd = "-y -i \"$inputPath\" -vn -ac 2 -ar 48000 -c:a aac -b:a 256k \"${outFile.absolutePath}\""
            val session = FFmpegKit.execute(cmd)
            if (!ReturnCode.isSuccess(session.returnCode) || !outFile.exists() || outFile.length() == 0L) {
                if (outFile.exists()) outFile.delete()
                return@withContext Result.failure(
                    IllegalStateException("Could not extract audio track from video (code=${session.returnCode})")
                )
            }
            Result.success(outFile)
        } catch (e: Exception) {
            if (outFile.exists()) outFile.delete()
            Result.failure(e)
        }
    }

    /**
     * Returns a persistent app-private output file inside filesDir/enhanced_audio/ so
     * saved .lcprj projects retain their Studio Sound audio across app restarts.
     */
    fun createPersistentEnhancedFile(context: Context, providerId: String): File {
        val dir = File(context.filesDir, "enhanced_audio").apply { mkdirs() }
        return File(dir, "studio_${providerId}_${System.currentTimeMillis()}.m4a")
    }
}
