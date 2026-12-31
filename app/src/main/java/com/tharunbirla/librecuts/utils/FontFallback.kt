package com.tharunbirla.librecuts.utils

import java.io.File

/**
 * FFmpeg's drawtext filter uses exactly one font file and has no per-glyph fallback,
 * so the file has to be picked according to the text being drawn.
 */
object FontFallback {
    const val THAI_FONT = "Sarabun-Thai-Regular.ttf"

    private val SARA_AM = Regex("([\u0E48-\u0E4B]*)\u0E33")

    /**
     * @param chosen  font selected by the user, or null
     * @param default bundled default font; fallback fonts are expected next to it
     */
    fun resolve(text: String, chosen: String?, default: String?): String? {
        if (chosen != null && chosen != default && File(chosen).isFile) return chosen
        if (default != null && text.any { it in '\u0E00'..'\u0E7F' }) {
            val thai = File(default).resolveSibling(THAI_FONT)
            if (thai.isFile) return thai.path
        }
        return default
    }

    /**
     * FFmpeg 8.0 drawtext shapes everything as Latin, so SARA AM has to be decomposed
     * here (nikhahit goes before the tone mark). Only done for the bundled Thai font,
     * which is patched to position the result correctly (tools/patch_thai_font.py).
     */
    fun prepare(text: String, font: String?): String =
        if (font != null && File(font).name == THAI_FONT) SARA_AM.replace(text, "\u0E4D$1\u0E32") else text
}
