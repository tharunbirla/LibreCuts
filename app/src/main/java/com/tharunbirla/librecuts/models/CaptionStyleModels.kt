package com.tharunbirla.librecuts.models

import java.io.Serializable

enum class CaptionDisplayMode(val label: String) : Serializable {
    FULL_SENTENCE("Sentence"),
    THREE_WORDS("3 Words"),
    WORD_BY_WORD("1 Word")
}

enum class CaptionTextCase(val label: String, val shortBadge: String) : Serializable {
    NORMAL("Normal", "Aa"),
    UPPERCASE("UPPER", "AA"),
    LOWERCASE("lower", "aa"),
    TITLE_CASE("Title", "Ab")
}

enum class CaptionHighlightStyle(val label: String) : Serializable {
    TEXT_COLOR("Color"),
    HIGHLIGHT_PILL("Pill"),
    BOTH("Color + Pill"),
    NONE("Off")
}

enum class CaptionWordAnimation(val label: String) : Serializable {
    NONE("Static"),
    POP("Pop"),
    KARAOKE_FADE("Fade")
}

data class SubtitleWord(
    val text: String,
    val startTimeMs: Long,
    val endTimeMs: Long
) : Serializable

/**
 * CapCut-style caption template & styling configuration persisted inside `EditOperation.AddSubtitles`.
 * All fields use primitives/strings/enums for clean Gson serialization in `.lcprj` project files.
 */
data class CaptionStyleConfig(
    val templateId: String = "classic",
    val displayMode: CaptionDisplayMode = CaptionDisplayMode.FULL_SENTENCE,
    val textCase: CaptionTextCase = CaptionTextCase.NORMAL,

    // Foreground text styling
    val textColor: String = "#FFFFFF",
    val textOpacity: Float = 1.0f,
    val isBold: Boolean = true,
    val isItalic: Boolean = false,
    val letterSpacing: Float = 0f,

    // Active spoken word + foreground highlight pill styling
    val highlightStyle: CaptionHighlightStyle = CaptionHighlightStyle.TEXT_COLOR,
    val activeWordColor: String = "#FFD60A",
    val highlightColor: String = "#FF2A6D",
    val highlightOpacity: Float = 1.0f,
    val highlightCornerRadiusDp: Float = 10f,
    val wordAnimation: CaptionWordAnimation = CaptionWordAnimation.NONE,
    val activeWordScale: Float = 1.14f,

    // Caption backdrop / background box styling
    val backgroundColor: String = "#000000",
    val backgroundOpacity: Float = 0.55f,
    val backgroundCornerRadiusDp: Float = 12f,
    val backgroundPaddingHorizontalDp: Float = 12f,
    val backgroundPaddingVerticalDp: Float = 6f,

    // CapCut-inspired outline, drop shadow & neon glow
    val strokeWidthDp: Float = 1.5f,
    val strokeColor: String = "#000000",
    val shadowEnabled: Boolean = true,
    val glowEnabled: Boolean = false,
    val glowColor: String = "#00E5FF",

    // Global timing nudge (-500ms..+500ms) for Bluetooth latency or imported SRT fine-tuning
    val syncOffsetMs: Long = 0L
) : Serializable {

    fun hasBackgroundBox(): Boolean =
        backgroundColor.isNotBlank() &&
            !backgroundColor.equals("none", ignoreCase = true) &&
            backgroundOpacity > 0.01f
}

data class CaptionTemplatePreset(
    val id: String,
    val name: String,
    val previewWordA: String,
    val previewWordActive: String,
    val style: CaptionStyleConfig,
    val recommendedFontSize: Int
)

object CaptionTemplateCatalog {

    val presets: List<CaptionTemplatePreset> = listOf(
        CaptionTemplatePreset(
            id = "classic",
            name = "Classic",
            previewWordA = "Hello",
            previewWordActive = "World",
            recommendedFontSize = 22,
            style = CaptionStyleConfig(
                templateId = "classic",
                displayMode = CaptionDisplayMode.FULL_SENTENCE,
                textCase = CaptionTextCase.NORMAL,
                textColor = "#FFFFFF",
                textOpacity = 1.0f,
                isBold = true,
                highlightStyle = CaptionHighlightStyle.TEXT_COLOR,
                activeWordColor = "#FFD60A",
                highlightColor = "#FF2A6D",
                highlightOpacity = 1.0f,
                highlightCornerRadiusDp = 10f,
                wordAnimation = CaptionWordAnimation.NONE,
                backgroundColor = "#000000",
                backgroundOpacity = 0.55f,
                backgroundCornerRadiusDp = 10f,
                strokeWidthDp = 1.5f,
                strokeColor = "#000000",
                shadowEnabled = true
            )
        ),
        CaptionTemplatePreset(
            id = "hormozi_pop",
            name = "Hormozi",
            previewWordA = "WATCH",
            previewWordActive = "THIS",
            recommendedFontSize = 30,
            style = CaptionStyleConfig(
                templateId = "hormozi_pop",
                displayMode = CaptionDisplayMode.THREE_WORDS,
                textCase = CaptionTextCase.UPPERCASE,
                textColor = "#FFFFFF",
                textOpacity = 1.0f,
                isBold = true,
                highlightStyle = CaptionHighlightStyle.TEXT_COLOR,
                activeWordColor = "#FFD60A",
                highlightColor = "#39FF14",
                highlightOpacity = 1.0f,
                highlightCornerRadiusDp = 10f,
                wordAnimation = CaptionWordAnimation.POP,
                activeWordScale = 1.16f,
                backgroundColor = "none",
                backgroundOpacity = 0f,
                backgroundCornerRadiusDp = 10f,
                strokeWidthDp = 5f,
                strokeColor = "#000000",
                shadowEnabled = true
            )
        ),
        CaptionTemplatePreset(
            id = "neon_pill",
            name = "Neon Pill",
            previewWordA = "Speak",
            previewWordActive = "bold",
            recommendedFontSize = 24,
            style = CaptionStyleConfig(
                templateId = "neon_pill",
                displayMode = CaptionDisplayMode.FULL_SENTENCE,
                textCase = CaptionTextCase.NORMAL,
                textColor = "#FFFFFF",
                textOpacity = 0.92f,
                isBold = true,
                highlightStyle = CaptionHighlightStyle.BOTH,
                activeWordColor = "#FFFFFF",
                highlightColor = "#FF2A6D",
                highlightOpacity = 1.0f,
                highlightCornerRadiusDp = 14f,
                wordAnimation = CaptionWordAnimation.POP,
                activeWordScale = 1.08f,
                backgroundColor = "#000000",
                backgroundOpacity = 0.45f,
                backgroundCornerRadiusDp = 14f,
                strokeWidthDp = 0f,
                strokeColor = "#000000",
                shadowEnabled = true
            )
        ),
        CaptionTemplatePreset(
            id = "karaoke_lime",
            name = "Karaoke",
            previewWordA = "Drop",
            previewWordActive = "now",
            recommendedFontSize = 26,
            style = CaptionStyleConfig(
                templateId = "karaoke_lime",
                displayMode = CaptionDisplayMode.THREE_WORDS,
                textCase = CaptionTextCase.UPPERCASE,
                textColor = "#FFFFFF",
                textOpacity = 1.0f,
                isBold = true,
                highlightStyle = CaptionHighlightStyle.BOTH,
                activeWordColor = "#0A0A0A",
                highlightColor = "#39FF14",
                highlightOpacity = 1.0f,
                highlightCornerRadiusDp = 12f,
                wordAnimation = CaptionWordAnimation.POP,
                activeWordScale = 1.10f,
                backgroundColor = "#111111",
                backgroundOpacity = 0.72f,
                backgroundCornerRadiusDp = 14f,
                strokeWidthDp = 0f,
                strokeColor = "#000000",
                shadowEnabled = false
            )
        ),
        CaptionTemplatePreset(
            id = "viral_one_word",
            name = "1-Word",
            previewWordA = "",
            previewWordActive = "BOOM",
            recommendedFontSize = 36,
            style = CaptionStyleConfig(
                templateId = "viral_one_word",
                displayMode = CaptionDisplayMode.WORD_BY_WORD,
                textCase = CaptionTextCase.UPPERCASE,
                textColor = "#FFFFFF",
                textOpacity = 1.0f,
                isBold = true,
                highlightStyle = CaptionHighlightStyle.BOTH,
                activeWordColor = "#FFFFFF",
                highlightColor = "#FF3B30",
                highlightOpacity = 1.0f,
                highlightCornerRadiusDp = 16f,
                wordAnimation = CaptionWordAnimation.POP,
                activeWordScale = 1.15f,
                backgroundColor = "none",
                backgroundOpacity = 0f,
                backgroundCornerRadiusDp = 16f,
                strokeWidthDp = 3f,
                strokeColor = "#000000",
                shadowEnabled = true
            )
        ),
        CaptionTemplatePreset(
            id = "minimal_fade",
            name = "Minimal",
            previewWordA = "Clean",
            previewWordActive = "cuts",
            recommendedFontSize = 24,
            style = CaptionStyleConfig(
                templateId = "minimal_fade",
                displayMode = CaptionDisplayMode.FULL_SENTENCE,
                textCase = CaptionTextCase.NORMAL,
                textColor = "#FFFFFF",
                textOpacity = 1.0f,
                isBold = true,
                highlightStyle = CaptionHighlightStyle.TEXT_COLOR,
                activeWordColor = "#00E5FF",
                highlightColor = "#00E5FF",
                highlightOpacity = 0.25f,
                highlightCornerRadiusDp = 8f,
                wordAnimation = CaptionWordAnimation.KARAOKE_FADE,
                backgroundColor = "none",
                backgroundOpacity = 0f,
                backgroundCornerRadiusDp = 8f,
                strokeWidthDp = 3.5f,
                strokeColor = "#000000",
                shadowEnabled = true
            )
        ),
        CaptionTemplatePreset(
            id = "podcast_gold",
            name = "Podcast",
            previewWordA = "Studio",
            previewWordActive = "Talk",
            recommendedFontSize = 23,
            style = CaptionStyleConfig(
                templateId = "podcast_gold",
                displayMode = CaptionDisplayMode.FULL_SENTENCE,
                textCase = CaptionTextCase.TITLE_CASE,
                textColor = "#FFD60A",
                textOpacity = 1.0f,
                isBold = true,
                highlightStyle = CaptionHighlightStyle.TEXT_COLOR,
                activeWordColor = "#FFFFFF",
                highlightColor = "#FFD60A",
                highlightOpacity = 0.25f,
                highlightCornerRadiusDp = 10f,
                wordAnimation = CaptionWordAnimation.KARAOKE_FADE,
                backgroundColor = "#121212",
                backgroundOpacity = 0.85f,
                backgroundCornerRadiusDp = 16f,
                strokeWidthDp = 0f,
                strokeColor = "#000000",
                shadowEnabled = true
            )
        ),
        CaptionTemplatePreset(
            id = "cyber_glow",
            name = "Glow",
            previewWordA = "CYBER",
            previewWordActive = "VIBE",
            recommendedFontSize = 28,
            style = CaptionStyleConfig(
                templateId = "cyber_glow",
                displayMode = CaptionDisplayMode.THREE_WORDS,
                textCase = CaptionTextCase.UPPERCASE,
                textColor = "#FFFFFF",
                textOpacity = 1.0f,
                isBold = true,
                highlightStyle = CaptionHighlightStyle.TEXT_COLOR,
                activeWordColor = "#FF2A6D",
                highlightColor = "#7C3AED",
                highlightOpacity = 0.85f,
                highlightCornerRadiusDp = 12f,
                wordAnimation = CaptionWordAnimation.POP,
                activeWordScale = 1.14f,
                backgroundColor = "none",
                backgroundOpacity = 0f,
                backgroundCornerRadiusDp = 12f,
                strokeWidthDp = 2f,
                strokeColor = "#000000",
                shadowEnabled = false,
                glowEnabled = true,
                glowColor = "#00E5FF"
            )
        )
    )

    val colorSwatches: List<String> = listOf(
        "#FFFFFF",
        "#000000",
        "#FFD60A",
        "#FF2A6D",
        "#39FF14",
        "#00E5FF",
        "#FF3B30",
        "#FF9500",
        "#7C3AED",
        "#1C1C1E"
    )

    fun findById(id: String?): CaptionTemplatePreset =
        presets.firstOrNull { it.id == id } ?: presets.first()
}
