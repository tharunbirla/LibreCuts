package com.tharunbirla.librecuts.captions

import com.tharunbirla.librecuts.models.CaptionDisplayMode
import com.tharunbirla.librecuts.models.CaptionTemplateCatalog
import com.tharunbirla.librecuts.models.CaptionTextCase
import com.tharunbirla.librecuts.models.SubtitleCue
import com.tharunbirla.librecuts.models.SubtitleWord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptionWordTimingEngineTest {

    @Test
    fun textCaseTransformations_coverAllModes() {
        assertEquals("hello World", CaptionWordTimingEngine.applyTextCase("hello World", CaptionTextCase.NORMAL))
        assertEquals("HELLO WORLD", CaptionWordTimingEngine.applyTextCase("hello World", CaptionTextCase.UPPERCASE))
        assertEquals("hello world", CaptionWordTimingEngine.applyTextCase("HELLO World", CaptionTextCase.LOWERCASE))
        assertEquals("Don't Stop Now", CaptionWordTimingEngine.applyTextCase("don't STOP now", CaptionTextCase.TITLE_CASE))
    }

    @Test
    fun displayModes_splitIntoSentenceThreeWordsAndSingleWord() {
        val cue = SubtitleCue(
            startTimeMs = 1000L,
            endTimeMs = 4000L,
            text = "one two three four five six"
        )

        val full = CaptionWordTimingEngine.buildDisplayWindows(listOf(cue), CaptionDisplayMode.FULL_SENTENCE)
        assertEquals(1, full.size)
        assertEquals(6, full[0].words.size)

        val three = CaptionWordTimingEngine.buildDisplayWindows(listOf(cue), CaptionDisplayMode.THREE_WORDS)
        assertEquals(2, three.size)
        assertEquals(listOf("one", "two", "three"), three[0].words.map { it.text })
        assertEquals(listOf("four", "five", "six"), three[1].words.map { it.text })
        assertEquals(1000L, three[0].startTimeMs)
        assertEquals(three[1].startTimeMs, three[0].endTimeMs)
        assertEquals(4000L, three[1].endTimeMs)

        val single = CaptionWordTimingEngine.buildDisplayWindows(listOf(cue), CaptionDisplayMode.WORD_BY_WORD)
        assertEquals(6, single.size)
        assertEquals("one", single.first().words.single().text)
        assertEquals("six", single.last().words.single().text)
        assertEquals(1000L, single.first().startTimeMs)
        assertEquals(4000L, single.last().endTimeMs)
    }

    @Test
    fun resolveActiveState_usesExactProvidedWordTimings() {
        val words = listOf(
            SubtitleWord("Watch", 0L, 400L),
            SubtitleWord("this", 400L, 900L),
            SubtitleWord("pop", 900L, 1500L)
        )
        val cue = SubtitleCue(0L, 1500L, "Watch this pop", words)

        val stateMid = CaptionWordTimingEngine.resolveActiveState(
            cues = listOf(cue),
            timeMs = 650L,
            displayMode = CaptionDisplayMode.FULL_SENTENCE
        )
        assertNotNull(stateMid)
        assertEquals(1, stateMid!!.activeWordIndex)
        assertEquals("this", stateMid.window.words[stateMid.activeWordIndex].text)
        assertEquals(0.5f, stateMid.activeWordProgress, 0.05f)
    }

    @Test
    fun renderTimelineFrames_areContiguousAcrossEntireDuration() {
        val cues = listOf(
            SubtitleCue(500L, 1500L, "Hello world"),
            SubtitleCue(2500L, 3500L, "Next line here")
        )

        val frames = CaptionWordTimingEngine.buildRenderTimelineFrames(
            cues = cues,
            displayMode = CaptionDisplayMode.THREE_WORDS,
            totalDurationMs = 4000L
        )

        assertTrue(frames.isNotEmpty())
        assertEquals(0L, frames.first().startTimeMs)
        assertNull(frames.first().state) // initial silence 0..500ms
        assertEquals(4000L, frames.last().endTimeMs)
        assertNull(frames.last().state) // trailing silence 3500..4000ms

        for (i in 0 until frames.size - 1) {
            assertEquals("Frames must be contiguous", frames[i].endTimeMs, frames[i + 1].startTimeMs)
            assertTrue("Duration must be positive", frames[i].durationMs > 0L)
        }
    }

    @Test
    fun templateCatalog_hasUniquePresetsAndDefaultClassic() {
        val ids = CaptionTemplateCatalog.presets.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        assertTrue(CaptionTemplateCatalog.presets.size >= 8)
        assertEquals("classic", CaptionTemplateCatalog.findById(null).id)
        assertEquals(CaptionDisplayMode.FULL_SENTENCE, CaptionTemplateCatalog.findById("classic").style.displayMode)
    }

    @Test
    fun splitCueAt_splitsTextAndWordTimingsCleanly() {
        val words = listOf(
            SubtitleWord("Hello", 0L, 400L),
            SubtitleWord("world", 400L, 800L),
            SubtitleWord("welcome", 800L, 1200L),
            SubtitleWord("back", 1200L, 1600L)
        )
        val cues = listOf(SubtitleCue(0L, 1600L, "Hello world welcome back", words))

        val split = CaptionWordTimingEngine.splitCueAt(cues, cueIndex = 0, splitTimeMs = 820L)
        assertNotNull(split)
        assertEquals(2, split!!.size)
        assertEquals("Hello world", split[0].text)
        assertEquals("welcome back", split[1].text)
        assertEquals(split[1].startTimeMs, split[0].endTimeMs)
        assertEquals(2, split[0].words!!.size)
        assertEquals(2, split[1].words!!.size)
    }

    @Test
    fun rescaleAndShiftCueTiming_preserveWordProportionalSync() {
        val words = listOf(
            SubtitleWord("One", 1000L, 1500L),
            SubtitleWord("Two", 1500L, 2000L)
        )
        val cue = SubtitleCue(1000L, 2000L, "One Two", words)

        val shifted = CaptionWordTimingEngine.shiftCueTiming(cue, deltaMs = 500L)
        assertEquals(1500L, shifted.startTimeMs)
        assertEquals(2500L, shifted.endTimeMs)
        assertEquals(2000L, shifted.words!![1].startTimeMs)

        val stretched = CaptionWordTimingEngine.rescaleCueTiming(cue, newStartMs = 1000L, newEndMs = 3000L)
        assertEquals(1000L, stretched.startTimeMs)
        assertEquals(3000L, stretched.endTimeMs)
        assertEquals(2000L, stretched.words!![0].endTimeMs)
        assertEquals(2000L, stretched.words!![1].startTimeMs)
    }

    @Test
    fun displayWindows_preservePerChunkPositionSizeAndStyleOverrides() {
        val customStyle = CaptionTemplateCatalog.findById("hormozi_pop").style
        val cues = listOf(
            SubtitleCue(0L, 1000L, "Normal first line"),
            SubtitleCue(
                startTimeMs = 1000L,
                endTimeMs = 2000L,
                text = "Custom top punchline",
                relativeX = 0.5f,
                relativeY = 0.2f,
                fontSizeOverride = 36,
                styleOverride = customStyle
            )
        )

        val windows = CaptionWordTimingEngine.buildDisplayWindows(cues, CaptionDisplayMode.FULL_SENTENCE)
        assertEquals(2, windows.size)
        assertEquals(0, windows[0].cueIndex)
        assertNull(windows[0].cueRelativeY)
        assertNull(windows[0].cueFontSizeOverride)
        assertNull(windows[0].cueStyleOverride)

        assertEquals(1, windows[1].cueIndex)
        assertEquals(0.2f, windows[1].cueRelativeY!!, 0.001f)
        assertEquals(36, windows[1].cueFontSizeOverride)
        assertEquals("hormozi_pop", windows[1].cueStyleOverride?.templateId)
    }
}
