package com.tharunbirla.librecuts.ai

import com.tharunbirla.librecuts.ai.compiler.TimelineTimeMapper
import com.tharunbirla.librecuts.models.TimeRange
import com.tharunbirla.librecuts.models.TranscriptToken
import com.tharunbirla.librecuts.models.TranscriptTokenKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TimelineTimeMapperTest {

    @Test
    fun mapsSourceAndTimelineBidirectionallyAcrossJumpCuts() {
        // Original 10s video; cut 2000..4000 and 6000..7500 -> kept: [0..2000], [4000..6000], [7500..10000]
        val kept = listOf(
            TimeRange(0L, 2000L),
            TimeRange(4000L, 6000L),
            TimeRange(7500L, 10000L)
        )
        val mapper = TimelineTimeMapper(kept)

        assertEquals(6500L, mapper.totalEditedDurationMs)
        assertEquals(1000L, mapper.sourceToTimeline(1000L))
        assertNull(mapper.sourceToTimeline(3000L)) // inside cut
        assertEquals(2500L, mapper.sourceToTimeline(4500L))
        assertEquals(5000L, mapper.sourceToTimeline(8500L))

        // Reverse mapping (playback highlight sync)
        assertEquals(1000L, mapper.timelineToSource(1000L))
        assertEquals(4500L, mapper.timelineToSource(2500L))
        assertEquals(8500L, mapper.timelineToSource(5000L))
    }

    @Test
    fun remapsSubtitlesToPostCutTimestampsAndExcludesDeletedTokens() {
        val kept = listOf(
            TimeRange(0L, 2000L),
            TimeRange(4000L, 6000L)
        )
        val mapper = TimelineTimeMapper(kept)
        val tokens = listOf(
            TranscriptToken("w0", "Hello", 200L, 600L),
            TranscriptToken("w1", "world.", 650L, 1100L),
            TranscriptToken("w2", "um", 2200L, 2600L, TranscriptTokenKind.FILLER, isDeleted = true),
            TranscriptToken("w3", "Welcome", 4200L, 4700L),
            TranscriptToken("w4", "back.", 4750L, 5200L)
        )

        val cues = mapper.remapSubtitles(tokens)
        assertEquals(2, cues.size)
        assertEquals("Hello world.", cues[0].text)
        assertEquals(200L, cues[0].startTimeMs)
        assertEquals(1100L, cues[0].endTimeMs)

        assertEquals("Welcome back.", cues[1].text)
        assertEquals(2200L, cues[1].startTimeMs) // 4200ms source -> 2200ms edited timeline
        assertEquals(3200L, cues[1].endTimeMs)

        val srt = TimelineTimeMapper.formatSrt(cues)
        assertTrue(srt.contains("00:00:02,200 --> 00:00:03,200"))
    }
}
