package com.tharunbirla.librecuts

import com.tharunbirla.librecuts.utils.FontFallback
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class FontFallbackTest {
    @get:Rule
    val dir = TemporaryFolder()

    private fun font(name: String) = dir.newFile(name).path

    @Test
    fun latinTextKeepsDefaultFont() {
        val roboto = font("Roboto-Regular.ttf")
        font(FontFallback.THAI_FONT)
        assertEquals(roboto, FontFallback.resolve("Hello", null, roboto))
    }

    @Test
    fun thaiTextUsesThaiFont() {
        val roboto = font("Roboto-Regular.ttf")
        val thai = font(FontFallback.THAI_FONT)
        assertEquals(thai, FontFallback.resolve("Hello \u0E44\u0E17\u0E22", null, roboto))
        assertEquals(thai, FontFallback.resolve("\u0E44\u0E17\u0E22", roboto, roboto))
    }

    @Test
    fun userSelectedFontWins() {
        val roboto = font("Roboto-Regular.ttf")
        font(FontFallback.THAI_FONT)
        val custom = font("Kanit.ttf")
        assertEquals(custom, FontFallback.resolve("\u0E44\u0E17\u0E22", custom, roboto))
    }

    @Test
    fun saraAmIsDecomposedAroundToneMarkForBundledThaiFont() {
        val thai = File(dir.root, FontFallback.THAI_FONT).path
        assertEquals("\u0E19\u0E4D\u0E49\u0E32", FontFallback.prepare("\u0E19\u0E49\u0E33", thai))
        assertEquals("\u0E17\u0E4D\u0E32", FontFallback.prepare("\u0E17\u0E33", thai))
        assertEquals("\u0E19\u0E49\u0E33", FontFallback.prepare("\u0E19\u0E49\u0E33", "Kanit.ttf"))
    }

    @Test
    fun missingSelectedFontFallsBack() {
        val roboto = font("Roboto-Regular.ttf")
        assertEquals(roboto, FontFallback.resolve("Hello", "Roboto-Regular", roboto))
    }
}
