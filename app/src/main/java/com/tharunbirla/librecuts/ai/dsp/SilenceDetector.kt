package com.tharunbirla.librecuts.ai.dsp

import android.content.Context
import android.net.Uri
import android.util.Log
import com.antonkarpenko.ffmpegkit.FFmpegKit
import com.antonkarpenko.ffmpegkit.FFmpegKitConfig
import com.antonkarpenko.ffmpegkit.ReturnCode
import com.tharunbirla.librecuts.models.TimeRange
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * 10ms-resolution RMS dBFS energy envelope for a single audio stream.
 * Pure data container so DSP algorithms & unit tests run on the JVM without Android dependencies.
 */
class AudioEnergyEnvelope(
    val frameDurationMs: Int = 10,
    val rmsDbFrames: FloatArray,
    val totalDurationMs: Long
) {
    val frameCount: Int get() = rmsDbFrames.size

    fun dbAtMs(timeMs: Long): Float {
        if (rmsDbFrames.isEmpty()) return SILENCE_FLOOR_DB
        val idx = (timeMs / frameDurationMs).toInt().coerceIn(0, rmsDbFrames.lastIndex)
        return rmsDbFrames[idx]
    }

    fun indexForMs(timeMs: Long): Int {
        if (rmsDbFrames.isEmpty()) return 0
        return (timeMs / frameDurationMs).toInt().coerceIn(0, rmsDbFrames.lastIndex)
    }

    fun msForIndex(index: Int): Long = index.toLong() * frameDurationMs.toLong()

    companion object {
        const val SILENCE_FLOOR_DB = -90f
    }
}

data class AudioAnalysisResult(
    val envelope: AudioEnergyEnvelope,
    val silenceIntervals: List<TimeRange>,
    val speechIslands: List<TimeRange>,
    val estimatedNoiseFloorDb: Float
)

/**
 * Deterministic, 100% offline audio DSP analyzer using bundled FFmpegKit.
 * Streams 16kHz mono s16le PCM to compute 10ms RMS dBFS frames without loading huge files into RAM.
 */
object SilenceDetector {
    private const val TAG = "SilenceDetector"
    private const val SAMPLE_RATE = 16000
    private const val FRAME_DURATION_MS = 10
    private const val SAMPLES_PER_FRAME = (SAMPLE_RATE * FRAME_DURATION_MS) / 1000 // 160 samples = 320 bytes

    suspend fun analyzeAudio(
        context: Context,
        sourceUri: Uri,
        thresholdDb: Float = -35f,
        minSilenceMs: Long = 400L
    ): Result<AudioAnalysisResult> = withContext(Dispatchers.IO) {
        val pcmFile = File(context.cacheDir, "ai_dsp_pcm_${System.currentTimeMillis()}.raw")
        try {
            val inputPath = if (sourceUri.scheme == "content") {
                FFmpegKitConfig.getSafParameterForRead(context, sourceUri)
            } else {
                sourceUri.path ?: sourceUri.toString()
            }

            val cmd = "-y -i \"$inputPath\" -vn -ac 1 -ar $SAMPLE_RATE -f s16le \"${pcmFile.absolutePath}\""
            val session = FFmpegKit.execute(cmd)
            if (!ReturnCode.isSuccess(session.returnCode) || !pcmFile.exists() || pcmFile.length() == 0L) {
                return@withContext Result.failure(
                    IllegalStateException("Failed to extract audio PCM for silence analysis (code=${session.returnCode})")
                )
            }

            val envelope = computeEnvelopeFromPcmFile(pcmFile)
            val result = classifyEnvelope(envelope, thresholdDb, minSilenceMs)
            Result.success(result)
        } catch (e: Exception) {
            Log.e(TAG, "Silence analysis failed", e)
            Result.failure(e)
        } finally {
            if (pcmFile.exists()) pcmFile.delete()
        }
    }

    /**
     * Re-runs silence & speech classification on an already-extracted envelope (instant slider updates).
     */
    fun classifyEnvelope(
        envelope: AudioEnergyEnvelope,
        thresholdDb: Float = -35f,
        minSilenceMs: Long = 400L
    ): AudioAnalysisResult {
        val frames = envelope.rmsDbFrames
        if (frames.isEmpty()) {
            return AudioAnalysisResult(envelope, emptyList(), emptyList(), AudioEnergyEnvelope.SILENCE_FLOOR_DB)
        }

        val noiseFloor = estimateNoiseFloorDb(frames)
        val silences = mutableListOf<TimeRange>()
        val minFrames = (minSilenceMs / envelope.frameDurationMs).toInt().coerceAtLeast(1)

        var runStart = -1
        for (i in frames.indices) {
            val isSilent = frames[i] < thresholdDb
            if (isSilent) {
                if (runStart == -1) runStart = i
            } else {
                if (runStart != -1) {
                    val runLen = i - runStart
                    if (runLen >= minFrames) {
                        silences.add(
                            TimeRange(
                                startMs = envelope.msForIndex(runStart),
                                endMs = envelope.msForIndex(i).coerceAtMost(envelope.totalDurationMs)
                            )
                        )
                    }
                    runStart = -1
                }
            }
        }
        if (runStart != -1) {
            val runLen = frames.size - runStart
            if (runLen >= minFrames) {
                silences.add(
                    TimeRange(
                        startMs = envelope.msForIndex(runStart),
                        endMs = envelope.totalDurationMs
                    )
                )
            }
        }

        val speechIslands = invertIntervals(silences, envelope.totalDurationMs)
        return AudioAnalysisResult(
            envelope = envelope,
            silenceIntervals = silences,
            speechIslands = speechIslands,
            estimatedNoiseFloorDb = noiseFloor
        )
    }

    internal fun computeEnvelopeFromPcmFile(pcmFile: File): AudioEnergyEnvelope {
        val totalBytes = pcmFile.length()
        val bytesPerFrame = SAMPLES_PER_FRAME * 2
        val totalFrames = (totalBytes / bytesPerFrame).toInt()
        if (totalFrames <= 0) {
            return AudioEnergyEnvelope(FRAME_DURATION_MS, FloatArray(0), 0L)
        }

        val dbFrames = FloatArray(totalFrames)
        val buffer = ByteArray(bytesPerFrame * 256) // ~80 KB streaming buffer
        var frameIdx = 0
        var leftoverBytes = 0

        BufferedInputStream(FileInputStream(pcmFile), buffer.size).use { input ->
            while (frameIdx < totalFrames) {
                val read = input.read(buffer, leftoverBytes, buffer.size - leftoverBytes)
                if (read <= 0) break
                val available = leftoverBytes + read
                val fullFrames = available / bytesPerFrame
                var offset = 0
                for (f in 0 until fullFrames) {
                    if (frameIdx >= totalFrames) break
                    var sumSq = 0.0
                    for (s in 0 until SAMPLES_PER_FRAME) {
                        val lo = buffer[offset].toInt() and 0xFF
                        val hi = buffer[offset + 1].toInt()
                        val sample = (hi shl 8) or lo
                        val norm = sample / 32768.0
                        sumSq += norm * norm
                        offset += 2
                    }
                    val rms = sqrt(sumSq / SAMPLES_PER_FRAME)
                    dbFrames[frameIdx++] = if (rms <= 1e-5) {
                        AudioEnergyEnvelope.SILENCE_FLOOR_DB
                    } else {
                        (20.0 * log10(rms)).toFloat().coerceIn(AudioEnergyEnvelope.SILENCE_FLOOR_DB, 0f)
                    }
                }
                leftoverBytes = available - offset
                if (leftoverBytes > 0) {
                    System.arraycopy(buffer, offset, buffer, 0, leftoverBytes)
                }
            }
        }

        val finalFrames = if (frameIdx == totalFrames) dbFrames else dbFrames.copyOf(frameIdx)
        val totalDurationMs = finalFrames.size.toLong() * FRAME_DURATION_MS.toLong()
        return AudioEnergyEnvelope(FRAME_DURATION_MS, finalFrames, totalDurationMs)
    }

    private fun estimateNoiseFloorDb(frames: FloatArray): Float {
        val sorted = frames.copyOf().also { it.sort() }
        val p15Index = (sorted.size * 0.15f).toInt().coerceIn(0, sorted.lastIndex)
        return sorted[p15Index]
    }

    private fun invertIntervals(cuts: List<TimeRange>, totalDurationMs: Long): List<TimeRange> {
        if (totalDurationMs <= 0L) return emptyList()
        if (cuts.isEmpty()) return listOf(TimeRange(0L, totalDurationMs))
        val kept = mutableListOf<TimeRange>()
        var cursor = 0L
        for (cut in cuts.sortedBy { it.startMs }) {
            val s = cut.startMs.coerceIn(0L, totalDurationMs)
            val e = cut.endMs.coerceIn(s, totalDurationMs)
            if (s > cursor) {
                kept.add(TimeRange(cursor, s))
            }
            if (e > cursor) cursor = e
        }
        if (cursor < totalDurationMs) {
            kept.add(TimeRange(cursor, totalDurationMs))
        }
        return kept
    }
}
