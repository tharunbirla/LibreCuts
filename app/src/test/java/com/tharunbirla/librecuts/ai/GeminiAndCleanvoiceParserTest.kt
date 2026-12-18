package com.tharunbirla.librecuts.ai

import com.tharunbirla.librecuts.ai.audio.AudioChunkPreparer
import com.tharunbirla.librecuts.ai.audio.CleanvoiceAudioEnhancer
import com.tharunbirla.librecuts.ai.provider.AiToolAction
import com.tharunbirla.librecuts.ai.provider.GeminiResponseParser
import com.tharunbirla.librecuts.models.TimeRange
import com.tharunbirla.librecuts.models.TranscriptIssueTag
import com.tharunbirla.librecuts.models.TranscriptTokenKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GeminiAndCleanvoiceParserTest {

    @Test
    fun parsesAnchoredGeminiChunkAnalysisWithOffsetAndIssues() {
        val innerJson = """
            {
              "words": [
                {"text": "So", "start_ms": 100, "end_ms": 300, "is_filler": false},
                {"text": "um", "start_ms": 350, "end_ms": 600, "is_filler": true},
                {"text": "today", "start_ms": 700, "end_ms": 1100, "is_filler": false},
                {"text": "we", "start_ms": 1200, "end_ms": 1400, "is_filler": false}
              ],
              "issues": [
                {"start_ms": 350, "end_ms": 600, "category": "FILLER", "reason": "Filler um"},
                {"start_ms": 1150, "end_ms": 1450, "category": "FALSE_START", "reason": "Abandoned phrase"}
              ]
            }
        """.trimIndent().replace("\"", "\\\"").replace("\n", "\\n")

        val responseBody = """
            {
              "candidates": [{
                "content": {
                  "parts": [{ "text": "$innerJson" }]
                }
              }]
            }
        """.trimIndent()

        val res = GeminiResponseParser.parseChunkAnalysisResponse(
            responseBody = responseBody,
            chunkOffsetMs = 60_000L,
            chunkDurationMs = 75_000L,
            chunkIndex = 1
        )
        assertTrue(res.isSuccess)
        val parsed = res.getOrThrow()
        assertEquals(4, parsed.words.size)
        assertEquals(60_100L, parsed.words[0].sourceStartMs)
        assertEquals(TranscriptTokenKind.FILLER, parsed.words[1].kind)
        assertEquals(TranscriptIssueTag.FILLER, parsed.words[1].issueTag)
        assertEquals(TranscriptIssueTag.FALSE_START, parsed.words[3].issueTag)
    }

    @Test
    fun parsesGeminiToolCallPromptProposal() {
        val responseBody = """
            {
              "candidates": [{
                "content": {
                  "parts": [
                    { "text": "Removing the intro and adding captions." },
                    {
                      "functionCall": {
                        "name": "delete_token_ranges",
                        "args": {
                          "ranges": [
                            { "start_token_id": "c0_w0", "end_token_id": "c0_w5", "reason": "Rambling intro" }
                          ]
                        }
                      }
                    },
                    {
                      "functionCall": {
                        "name": "generate_captions",
                        "args": { "font_size": 24, "color_hex": "#FFFF00" }
                      }
                    }
                  ]
                }
              }]
            }
        """.trimIndent()

        val res = GeminiResponseParser.parsePromptEditResponse(responseBody)
        assertTrue(res.isSuccess)
        val proposal = res.getOrThrow()
        assertEquals("Removing the intro and adding captions.", proposal.summary)
        assertEquals(2, proposal.actions.size)
        assertTrue(proposal.actions[0] is AiToolAction.DeleteTokenRanges)
        assertTrue(proposal.actions[1] is AiToolAction.GenerateCaptions)
        assertEquals("#FFFF00", (proposal.actions[1] as AiToolAction.GenerateCaptions).colorHex)
    }

    @Test
    fun parsesCleanvoiceApiResponsesAndDisablesCutsForStudioSound() {
        val reqJson = CleanvoiceAudioEnhancer.buildStudioSoundRequestJson("https://example.com/a.m4a")
        assertTrue(reqJson.contains("\"studio_sound\":true"))
        assertTrue(reqJson.contains("\"fillers\":false"))
        assertTrue(reqJson.contains("\"long_silences\":false"))

        assertEquals(
            "https://upload.cleanvoice.ai/signed?sig=1",
            CleanvoiceAudioEnhancer.parseSignedUrl("""{"signedUrl":"https://upload.cleanvoice.ai/signed?sig=1"}""")
        )
        assertEquals("edit_123", CleanvoiceAudioEnhancer.parseEditId("""{"id":"edit_123"}"""))

        val done = CleanvoiceAudioEnhancer.parsePollStatus(
            """{"status":"SUCCESS","result":{"download_url":"https://cdn.cleanvoice.ai/out.wav"}}"""
        )
        assertTrue(done is CleanvoiceAudioEnhancer.PollStatus.Completed)
        assertEquals("https://cdn.cleanvoice.ai/out.wav", (done as CleanvoiceAudioEnhancer.PollStatus.Completed).downloadUrl)
    }

    @Test
    fun parsesHighlightToolCallAndPureQuestionAnswer() {
        val highlightBody = """
            {
              "candidates": [{
                "content": {
                  "parts": [
                    { "text": "Highlighted 1 key moment at [0:12]." },
                    {
                      "functionCall": {
                        "name": "highlight_token_ranges",
                        "args": {
                          "ranges": [
                            { "start_token_id": "c0_w2", "end_token_id": "c0_w6", "reason": "Main hook" }
                          ]
                        }
                      }
                    }
                  ]
                }
              }]
            }
        """.trimIndent()

        val hlRes = GeminiResponseParser.parsePromptEditResponse(highlightBody)
        assertTrue(hlRes.isSuccess)
        val hlProposal = hlRes.getOrThrow()
        assertEquals(1, hlProposal.actions.size)
        assertTrue(hlProposal.actions[0] is AiToolAction.HighlightRanges)

        val qaBody = """
            {
              "candidates": [{
                "content": {
                  "parts": [
                    { "text": "You mentioned pricing at [1:05]." }
                  ]
                }
              }]
            }
        """.trimIndent()

        val qaRes = GeminiResponseParser.parsePromptEditResponse(qaBody)
        assertTrue(qaRes.isSuccess)
        assertTrue(qaRes.getOrThrow().actions.isEmpty())
        assertEquals("You mentioned pricing at [1:05].", qaRes.getOrThrow().summary)
    }

    @Test
    fun splitsLongVideoAtSilenceMidpoints() {
        val silences = listOf(
            TimeRange(72_000L, 74_000L), // midpoint 73_000L near 75s target
            TimeRange(148_000L, 150_000L) // midpoint 149_000L
        )
        val chunks = AudioChunkPreparer.computeSilenceAlignedChunkRanges(
            totalDurationMs = 200_000L,
            silenceIntervals = silences
        )
        assertEquals(3, chunks.size)
        assertEquals(TimeRange(0L, 73_000L), chunks[0])
        assertEquals(TimeRange(73_000L, 149_000L), chunks[1])
        assertEquals(TimeRange(149_000L, 200_000L), chunks[2])
    }
}
