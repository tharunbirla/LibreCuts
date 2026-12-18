package com.tharunbirla.librecuts.captions

import com.tharunbirla.librecuts.ai.dsp.AudioEnergyEnvelope
import com.tharunbirla.librecuts.models.SubtitleCue
import com.tharunbirla.librecuts.models.SubtitleWord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AcousticCaptionAlignerTest {

    @Test
    fun trimsSilentLeadInAndTrailingDrift() {
        // 3.0s audio (300 x 10ms frames): silence 0..600ms, speech 600..1800ms, silence 1800..3000ms
        val frames = FloatArray(300) { idx ->
            val ms = idx * 10L
            if (ms in 600L until 1800L) -18f else -65f
        }
        val env = AudioEnergyEnvelope(10, frames, 3000L)
        val driftedCue = SubtitleCue(startTimeMs = 0L, endTimeMs = 2400L, text = "Hello world today")

        val aligned = AcousticCaptionAligner.alignCuesToEnvelope(listOf(driftedCue), env, speechThresholdDb = -35f)
        assertEquals(1, aligned.size)
        val c = aligned[0]
        assertTrue("Expected start snapped near 600ms, got ${c.startTimeMs}", c.startTimeMs in 580L..640L)
        assertTrue("Expected end snapped near 1800ms, got ${c.endTimeMs}", c.endTimeMs in 1760L..1840L)
        assertNotNull(c.words)
        assertEquals(3, c.words!!.size)
    }

    @Test
    fun skipsInternalPauseInsidePhrase() {
        // 2.0s audio: Word 1 spoken at 200..600ms, silence 600..1200ms (600ms pause!), Word 2 spoken at 1200..1700ms
        val frames = FloatArray(200) { idx ->
            val ms = idx * 10L
            when {
                ms in 200L until 600L -> -16f
                ms in 1200L until 1700L -> -16f
                else -> -68f
            }
        }
        val env = AudioEnergyEnvelope(10, frames, 2000L)
        val cue = SubtitleCue(startTimeMs = 150L, endTimeMs = 1750L, text = "Hello world")

        val aligned = AcousticCaptionAligner.alignCuesToEnvelope(listOf(cue), env, speechThresholdDb = -35f)
        val words = aligned[0].words!!
        assertEquals(2, words.size)
        assertTrue("First word should start near 200ms, got ${words[0].startTimeMs}", words[0].startTimeMs in 190L..230L)
        assertTrue("Second word should start after pause near 1200ms, got ${words[1].startTimeMs}", words[1].startTimeMs >= 1150L)
    }

    @Test
    fun preservesExactProviderWordTimingsWhenPresent() {
        val frames = FloatArray(200) { -18f }
        val env = AudioEnergyEnvelope(10, frames, 2000L)
        val exactWords = listOf(
            SubtitleWord("Exact", 120L, 430L),
            SubtitleWord("sync", 450L, 810L)
        )
        val cue = SubtitleCue(120L, 810L, "Exact sync", exactWords)

        val aligned = AcousticCaptionAligner.alignCuesToEnvelope(listOf(cue), env)
        assertEquals(exactWords, aligned[0].words)
    }
}
