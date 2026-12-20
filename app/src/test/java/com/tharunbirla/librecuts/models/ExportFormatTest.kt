package com.tharunbirla.librecuts.models

import org.junit.Assert.assertEquals
import org.junit.Test

class ExportFormatTest {
    @Test
    fun extensionsAndMimeTypesMatchContainers() {
        val expected = mapOf(
            ExportFormat.MP4 to ("mp4" to "video/mp4"),
            ExportFormat.MKV to ("mkv" to "video/x-matroska"),
            ExportFormat.MOV to ("mov" to "video/quicktime"),
            ExportFormat.MP3 to ("mp3" to "audio/mpeg"),
            ExportFormat.OGG to ("ogg" to "audio/ogg")
        )
        assertEquals(expected, ExportFormat.entries.associateWith { it.extension to it.mimeType })
    }

    @Test
    fun selectorListsOnlyFormatsForCurrentMode() {
        assertEquals(listOf(ExportFormat.MP4, ExportFormat.MKV, ExportFormat.MOV), ExportFormat.forMode(false))
        assertEquals(listOf(ExportFormat.MP3, ExportFormat.OGG), ExportFormat.forMode(true))
        assertEquals(ExportFormat.MP4, ExportFormat.defaultFor(false))
        assertEquals(ExportFormat.MP3, ExportFormat.defaultFor(true))
    }

    @Test
    fun audioEncoderMatchesContainer() {
        for (format in ExportFormat.forMode(false)) {
            assertEquals("-c:a aac", format.audioOptions)
        }
        assertEquals("-c:a libmp3lame -b:a 192k", ExportFormat.MP3.audioOptions)
        assertEquals("-c:a libvorbis -q:a 5", ExportFormat.OGG.audioOptions)
    }

    @Test
    fun serviceUsesFormatIdWithLegacyModeAsFallback() {
        for (format in ExportFormat.entries) {
            assertEquals(format, ExportFormat.fromId(format.name, false))
        }
        for (id in listOf(null, "unknown")) {
            assertEquals(ExportFormat.MP4, ExportFormat.fromId(id, false))
            assertEquals(ExportFormat.MP3, ExportFormat.fromId(id, true))
        }
    }
}
