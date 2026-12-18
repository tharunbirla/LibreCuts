package com.tharunbirla.librecuts.ai

import com.tharunbirla.librecuts.ai.compiler.TimelineCutCompiler
import com.tharunbirla.librecuts.ai.dsp.BoundarySnapper
import com.tharunbirla.librecuts.models.TimeRange
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TimelineCutCompilerTest {

    @Test
    fun compilesRawCutsIntoKeptIntervalsAndTimeSaved() {
        val plan = TimelineCutCompiler.compileFromRawCuts(
            rawCuts = listOf(
                TimeRange(1000L, 2500L),
                TimeRange(6000L, 8000L)
            ),
            sourceDurationMs = 10_000L,
            envelope = null,
            snapConfig = BoundarySnapper.SnapConfig(
                preSpeechPaddingMs = 0L,
                postSpeechPaddingMs = 0L
            )
        )

        assertEquals(3, plan.keptSegments.size)
        assertEquals(TimeRange(0L, 1000L), plan.keptSegments[0])
        assertEquals(TimeRange(2500L, 6000L), plan.keptSegments[1])
        assertEquals(TimeRange(8000L, 10_000L), plan.keptSegments[2])
        assertEquals(6500L, plan.editedDurationMs)
        assertEquals(3500L, plan.totalRemovedMs)
    }

    @Test
    fun keepsSingleFullSegmentWhenNoCutsProvided() {
        val plan = TimelineCutCompiler.compileFromRawCuts(
            rawCuts = emptyList(),
            sourceDurationMs = 12_000L
        )
        assertEquals(1, plan.keptSegments.size)
        assertEquals(TimeRange(0L, 12_000L), plan.keptSegments[0])
        assertEquals(0L, plan.totalRemovedMs)
        assertTrue(plan.cutSegments.isEmpty())
    }
}
