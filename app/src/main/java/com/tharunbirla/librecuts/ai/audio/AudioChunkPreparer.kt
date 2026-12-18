package com.tharunbirla.librecuts.ai.audio

import android.content.Context
import android.net.Uri
import android.util.Log
import com.antonkarpenko.ffmpegkit.FFmpegKit
import com.antonkarpenko.ffmpegkit.FFmpegKitConfig
import com.antonkarpenko.ffmpegkit.ReturnCode
import com.tharunbirla.librecuts.ai.dsp.AudioAnalysisResult
import com.tharunbirla.librecuts.ai.dsp.SilenceDetector
import com.tharunbirla.librecuts.models.TimeRange
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

data class PreparedAudioChunk(
    val file: File,
    val startOffsetMs: Long,
    val endOffsetMs: Long,
    val localSpeechIslands: List<TimeRange>
)

data class SinglePassAudioBundle(
    val analysis: AudioAnalysisResult,
    val chunks: List<PreparedAudioChunk>
)

/**
 * Single-pass FFmpeg audio preparer:
 * Decodes the source video ONCE to output both 16kHz PCM (for 10ms silence DSP)
 * and a compact 16kHz 32kbps MP3 (~240 KB/min). Long videos (>105s) are sliced
 * at silence midpoints via instant `-c:a copy` on the MP3 with zero video re-reads.
 */
object AudioChunkPreparer {
    private const val TAG = "AudioChunkPreparer"
    private const val TARGET_CHUNK_MS = 75_000L
    private const val MAX_CHUNK_MS = 105_000L

    suspend fun analyzeAndPrepareSinglePass(
        context: Context,
        sourceUri: Uri,
        knownDurationMs: Long,
        thresholdDb: Float = -35f,
        minSilenceMs: Long = 400L,
        targetChunkMs: Long = TARGET_CHUNK_MS,
        maxChunkMs: Long = MAX_CHUNK_MS
    ): Result<SinglePassAudioBundle> = withContext(Dispatchers.IO) {
        val workDir = File(context.cacheDir, "ai_audio_sp_${System.currentTimeMillis()}").apply { mkdirs() }
        val pcmFile = File(workDir, "dsp.raw")
        val fullMp3 = File(workDir, "full.mp3")

        try {
            val inputPath = if (sourceUri.scheme == "content") {
                FFmpegKitConfig.getSafParameterForRead(context, sourceUri)
            } else {
                sourceUri.path ?: sourceUri.toString()
            }

            // Single-pass FFmpeg: read video ONCE -> write both PCM (for DSP) and compact MP3 (for AI)
            val singlePassCmd = "-y -i \"$inputPath\" " +
                "-vn -ac 1 -ar 16000 -f s16le \"${pcmFile.absolutePath}\" " +
                "-vn -ac 1 -ar 16000 -c:a libmp3lame -b:a 32k \"${fullMp3.absolutePath}\""

            val session = FFmpegKit.execute(singlePassCmd)
            if (!ReturnCode.isSuccess(session.returnCode) ||
                !pcmFile.exists() || pcmFile.length() == 0L ||
                !fullMp3.exists() || fullMp3.length() == 0L
            ) {
                workDir.deleteRecursively()
                return@withContext Result.failure(
                    IllegalStateException("Failed single-pass audio extraction (code=${session.returnCode})")
                )
            }

            val envelope = SilenceDetector.computeEnvelopeFromPcmFile(pcmFile)
            pcmFile.delete() // Free PCM immediately

            val analysis = SilenceDetector.classifyEnvelope(envelope, thresholdDb, minSilenceMs)
            val totalDurMs = knownDurationMs.takeIf { it > 0L } ?: envelope.totalDurationMs

            val splitRanges = computeSilenceAlignedChunkRanges(
                totalDurationMs = totalDurMs,
                silenceIntervals = analysis.silenceIntervals,
                targetChunkMs = targetChunkMs,
                maxChunkMs = maxChunkMs
            )

            // Fast path: single chunk (<= 105s) reuses full.mp3 directly with ZERO extra FFmpeg calls!
            if (splitRanges.size <= 1) {
                val range = splitRanges.firstOrNull() ?: TimeRange(0L, totalDurMs)
                val singleChunk = PreparedAudioChunk(
                    file = fullMp3,
                    startOffsetMs = range.startMs,
                    endOffsetMs = range.endMs,
                    localSpeechIslands = analysis.speechIslands
                )
                return@withContext Result.success(SinglePassAudioBundle(analysis, listOf(singleChunk)))
            }

            // Multi-chunk path: sample-accurate slicing (avoids MP3 frame-snap offset drift)
            val chunks = mutableListOf<PreparedAudioChunk>()
            for ((idx, range) in splitRanges.withIndex()) {
                val chunkFile = File(workDir, "chunk_$idx.mp3")
                val startSec = String.format(Locale.US, "%.3f", range.startMs / 1000.0)
                val durSec = String.format(Locale.US, "%.3f", range.durationMs / 1000.0)
                val sliceCmd = "-y -i \"${fullMp3.absolutePath}\" -ss $startSec -t $durSec -ac 1 -ar 16000 -c:a libmp3lame -b:a 32k \"${chunkFile.absolutePath}\""
                val sliceSession = FFmpegKit.execute(sliceCmd)
                if (!ReturnCode.isSuccess(sliceSession.returnCode) || !chunkFile.exists() || chunkFile.length() == 0L) {
                    workDir.deleteRecursively()
                    return@withContext Result.failure(
                        IllegalStateException("Failed to slice audio chunk $idx (code=${sliceSession.returnCode})")
                    )
                }

                val localIslands = analysis.speechIslands.mapNotNull { island ->
                    val s = maxOf(island.startMs, range.startMs) - range.startMs
                    val e = minOf(island.endMs, range.endMs) - range.startMs
                    if (e > s) TimeRange(s, e) else null
                }
                chunks.add(
                    PreparedAudioChunk(
                        file = chunkFile,
                        startOffsetMs = range.startMs,
                        endOffsetMs = range.endMs,
                        localSpeechIslands = localIslands
                    )
                )
            }
            fullMp3.delete()

            Result.success(SinglePassAudioBundle(analysis, chunks))
        } catch (e: Exception) {
            Log.e(TAG, "Single-pass audio prep failed", e)
            workDir.deleteRecursively()
            Result.failure(e)
        }
    }

    /**
     * Fast audio prep specifically for AI Captions: skips PCM silence DSP completely,
     * extracts a single lightweight 16kHz 24kbps MP3 once, and slices >120s clips via `-c:a copy`.
     */
    suspend fun prepareFastAudioForCaptions(
        context: Context,
        sourceUri: Uri,
        knownDurationMs: Long
    ): Result<List<PreparedAudioChunk>> = withContext(Dispatchers.IO) {
        val workDir = File(context.cacheDir, "ai_cap_audio_${System.currentTimeMillis()}").apply { mkdirs() }
        val fullMp3 = File(workDir, "captions.mp3")
        try {
            val inputPath = if (sourceUri.scheme == "content") {
                FFmpegKitConfig.getSafParameterForRead(context, sourceUri)
            } else {
                sourceUri.path ?: sourceUri.toString()
            }

            val extractCmd = "-y -i \"$inputPath\" -vn -ac 1 -ar 16000 -c:a libmp3lame -b:a 24k \"${fullMp3.absolutePath}\""
            val session = FFmpegKit.execute(extractCmd)
            if (!ReturnCode.isSuccess(session.returnCode) || !fullMp3.exists() || fullMp3.length() == 0L) {
                workDir.deleteRecursively()
                return@withContext Result.failure(
                    IllegalStateException("Failed to extract audio for captions (code=${session.returnCode})")
                )
            }

            val totalDurMs = knownDurationMs.takeIf { it > 0L } ?: 120_000L
            val splitRanges = computeSilenceAlignedChunkRanges(
                totalDurationMs = totalDurMs,
                silenceIntervals = emptyList(),
                targetChunkMs = 90_000L,
                maxChunkMs = 130_000L
            )

            if (splitRanges.size <= 1) {
                val range = splitRanges.firstOrNull() ?: TimeRange(0L, totalDurMs)
                return@withContext Result.success(
                    listOf(PreparedAudioChunk(fullMp3, range.startMs, range.endMs, emptyList()))
                )
            }

            val chunks = mutableListOf<PreparedAudioChunk>()
            for ((idx, range) in splitRanges.withIndex()) {
                val chunkFile = File(workDir, "cap_$idx.mp3")
                val startSec = String.format(Locale.US, "%.3f", range.startMs / 1000.0)
                val durSec = String.format(Locale.US, "%.3f", range.durationMs / 1000.0)
                val sliceCmd = "-y -ss $startSec -t $durSec -i \"${fullMp3.absolutePath}\" -c:a copy \"${chunkFile.absolutePath}\""
                val sliceSession = FFmpegKit.execute(sliceCmd)
                if (!ReturnCode.isSuccess(sliceSession.returnCode) || !chunkFile.exists() || chunkFile.length() == 0L) {
                    workDir.deleteRecursively()
                    return@withContext Result.failure(IllegalStateException("Failed to slice caption chunk $idx"))
                }
                chunks.add(PreparedAudioChunk(chunkFile, range.startMs, range.endMs, emptyList()))
            }
            fullMp3.delete()
            Result.success(chunks)
        } catch (e: Exception) {
            Log.e(TAG, "Fast caption audio prep failed", e)
            workDir.deleteRecursively()
            Result.failure(e)
        }
    }

    /**
     * Pure Kotlin chunk planner: splits [0, totalDurationMs] into windows near [TARGET_CHUNK_MS]
     * choosing the midpoint of a nearby silence interval whenever possible so no word is cut in half.
     */
    fun computeSilenceAlignedChunkRanges(
        totalDurationMs: Long,
        silenceIntervals: List<TimeRange>,
        targetChunkMs: Long = TARGET_CHUNK_MS,
        maxChunkMs: Long = MAX_CHUNK_MS
    ): List<TimeRange> {
        if (totalDurationMs <= 0L) return emptyList()
        if (totalDurationMs <= maxChunkMs) return listOf(TimeRange(0L, totalDurationMs))

        val ranges = mutableListOf<TimeRange>()
        var cursor = 0L
        while (cursor < totalDurationMs) {
            val remaining = totalDurationMs - cursor
            if (remaining <= maxChunkMs) {
                ranges.add(TimeRange(cursor, totalDurationMs))
                break
            }
            val idealSplit = cursor + targetChunkMs
            val searchMin = cursor + (targetChunkMs * 0.65).toLong()
            val searchMax = (cursor + maxChunkMs).coerceAtMost(totalDurationMs)

            val bestSilence = silenceIntervals
                .filter { mid ->
                    val center = (mid.startMs + mid.endMs) / 2L
                    center in searchMin..searchMax
                }
                .minByOrNull { s ->
                    kotlin.math.abs(((s.startMs + s.endMs) / 2L) - idealSplit)
                }

            val splitPoint = if (bestSilence != null) {
                (bestSilence.startMs + bestSilence.endMs) / 2L
            } else {
                idealSplit
            }.coerceIn(cursor + 10_000L, totalDurationMs)

            ranges.add(TimeRange(cursor, splitPoint))
            cursor = splitPoint
        }
        return ranges
    }

    fun cleanupChunks(chunks: List<PreparedAudioChunk>) {
        val parentDirs = chunks.mapNotNull { it.file.parentFile }.toSet()
        chunks.forEach { if (it.file.exists()) it.file.delete() }
        parentDirs.forEach { if (it.exists() && it.listFiles().isNullOrEmpty()) it.delete() }
    }
}
