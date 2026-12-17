package com.tharunbirla.librecuts.ai

import com.tharunbirla.librecuts.ai.dsp.AudioEnergyEnvelope
import com.tharunbirla.librecuts.ai.dsp.BoundarySnapper
import com.tharunbirla.librecuts.models.TimeRange
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BoundarySnapperTest {

    @Test
    fun snapsCutEdgesToQuietValleyAndAppliesSpeechPadding() {
        // 5 seconds (500 frames @ 10ms): speech at -15 dB, silence valley from 2000ms..3200ms at -60 dB
        val frames = FloatArray(500) { idx ->
            val ms = idx * 10L
            if (ms in 2000L..3200L) -60f else -15f
        }
        val envelope = AudioEnergyEnvelope(frameDurationMs = 10, rmsDbFrames = frames, totalDurationMs = 5000L)

        // Drifted raw LLM cut slightly overlaps speech (1900ms..3300ms)
        val rawCuts = listOf(TimeRange(1900L, 3300L))
        val refined = BoundarySnapper.refineCutIntervals(
            rawCuts = rawCuts,
            totalDurationMs = 5000L,
            envelope = envelope,
            config = BoundarySnapper.SnapConfig(
                preSpeechPaddingMs = 70L,
                postSpeechPaddingMs = 70L,
                snapSearchRadiusMs = 250L
            )
        )

        assertEquals(1, refined.size)
        val cut = refined.first()
        // Must NOT clip speech before 2000ms or after 3200ms
        assertTrue("Cut start (${cut.startMs}ms) should preserve speech before 2000ms", cut.startMs >= 2000L)
        assertTrue("Cut end (${cut.endMs}ms) should preserve speech after 3200ms", cut.endMs <= 3200L)
        assertTrue("Cut should still remove meaningful silence", cut.durationMs >= 600L)
    }

    @Test
    fun mergesTinyKeptFragmentsBelowMinKeepDuration() {
        val rawCuts = listOf(
            TimeRange(1000L, 2000L),
            TimeRange(2100L, 3000L) // Only 100ms kept between cuts (< 200ms minKeep)
        )
        val refined = BoundarySnapper.refineCutIntervals(
            rawCuts = rawCuts,
            totalDurationMs = 5000L,
            envelope = null,
            config = BoundarySnapper.SnapConfig(
                preSpeechPaddingMs = 0L,
                postSpeechPaddingMs = 0L,
                minKeepDurationMs = 200L
            )
        )

        assertEquals(1, refined.size)
        assertEquals(1000L, refined[0].startMs)
        assertEquals(3000L, refined[0].endMs)
    }

    @Test
    fun neverDeletesEntireVideo() {
        val rawCuts = listOf(TimeRange(0L, 5000L))
        val refined = BoundarySnapper.refineCutIntervals(
            rawCuts = rawCuts,
            totalDurationMs = 5000L,
            envelope = null
        )
        assertTrue(refined.isEmpty())
    }
}
