package com.tharunbirla.librecuts.ai

import com.tharunbirla.librecuts.ai.provider.AiToolAction
import com.tharunbirla.librecuts.ai.provider.UniversalProviderParsers
import com.tharunbirla.librecuts.models.TranscriptIssueTag
import com.tharunbirla.librecuts.models.TranscriptTokenKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UniversalProviderParserTest {

    @Test
    fun parsesOpenAiOpenRouterNvidiaToolCalls() {
        val body = """
            {
              "choices": [{
                "message": {
                  "role": "assistant",
                  "content": "Cutting the intro as requested.",
                  "tool_calls": [{
                    "id": "call_1",
                    "type": "function",
                    "function": {
                      "name": "delete_token_ranges",
                      "arguments": "{\"ranges\":[{\"start_token_id\":\"c0_w0\",\"end_token_id\":\"c0_w4\",\"reason\":\"intro\"}]}"
                    }
                  }]
                }
              }]
            }
        """.trimIndent()

        val res = UniversalProviderParsers.parseOpenAiChatProposal(body)
        assertTrue(res.isSuccess)
        val prop = res.getOrThrow()
        assertEquals("Cutting the intro as requested.", prop.summary)
        assertEquals(1, prop.actions.size)
        assertTrue(prop.actions[0] is AiToolAction.DeleteTokenRanges)
    }

    @Test
    fun parsesAnthropicClaudeToolUseBlocks() {
        val body = """
            {
              "content": [
                { "type": "text", "text": "Highlighted the main takeaway at [0:15]." },
                {
                  "type": "tool_use",
                  "id": "toolu_1",
                  "name": "highlight_token_ranges",
                  "input": {
                    "ranges": [{ "start_token_id": "c0_w10", "end_token_id": "c0_w18", "reason": "Key point" }]
                  }
                }
              ]
            }
        """.trimIndent()

        val res = UniversalProviderParsers.parseAnthropicProposal(body)
        assertTrue(res.isSuccess)
        val prop = res.getOrThrow()
        assertEquals("Highlighted the main takeaway at [0:15].", prop.summary)
        assertEquals(1, prop.actions.size)
        assertTrue(prop.actions[0] is AiToolAction.HighlightRanges)
    }

    @Test
    fun parsesWhisperVerboseJsonWordsAndCaptions() {
        val body = """
            {
              "words": [
                { "word": "Um", "start": 0.2, "end": 0.5 },
                { "word": "welcome", "start": 0.6, "end": 1.1 },
                { "word": "back", "start": 1.2, "end": 1.6 }
              ],
              "segments": [
                { "start": 0.6, "end": 1.6, "text": "welcome back" }
              ]
            }
        """.trimIndent()

        val words = UniversalProviderParsers.parseWhisperWords(body, chunkOffsetMs = 10_000L, chunkIndex = 0).getOrThrow()
        assertEquals(3, words.size)
        assertEquals(10_200L, words[0].sourceStartMs)
        assertEquals(TranscriptTokenKind.FILLER, words[0].kind)
        assertEquals(TranscriptIssueTag.FILLER, words[0].issueTag)

        val cues = UniversalProviderParsers.parseWhisperCaptionCues(body, chunkOffsetMs = 10_000L).getOrThrow()
        assertEquals(1, cues.size)
        assertEquals("welcome back", cues[0].text)
        assertEquals(10_600L, cues[0].startTimeMs)
    }
}
