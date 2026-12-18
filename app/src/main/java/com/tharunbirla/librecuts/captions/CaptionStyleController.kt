package com.tharunbirla.librecuts.captions

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.slider.Slider
import com.tharunbirla.librecuts.R
import com.tharunbirla.librecuts.models.CaptionDisplayMode
import com.tharunbirla.librecuts.models.CaptionHighlightStyle
import com.tharunbirla.librecuts.models.CaptionStyleConfig
import com.tharunbirla.librecuts.models.CaptionTemplateCatalog
import com.tharunbirla.librecuts.models.CaptionTemplatePreset
import com.tharunbirla.librecuts.models.CaptionTextCase
import com.tharunbirla.librecuts.models.CaptionWordAnimation
import com.tharunbirla.librecuts.models.EditOperation
import kotlin.math.roundToInt

/**
 * CapCut-style Caption Templates & Styling controller attached to `subtitles_editing_toolbar.xml`.
 * Supports live 60fps preview while dragging sliders and commits once on release to prevent ANRs.
 */
class CaptionStyleController(
    private val context: Context,
    private val toolbar: View,
    private val getCurrentSubtitleOp: () -> EditOperation.AddSubtitles?,
    private val getSelectedCueIndex: () -> Int? = { null },
    private val isApplyToAll: () -> Boolean = { true },
    private val onToggleApplyToAll: (Boolean) -> Unit = {},
    private val onPreviewSubtitleOp: (EditOperation.AddSubtitles) -> Unit,
    private val onCommitSubtitleOp: (EditOperation.AddSubtitles) -> Unit
) {
    private val density = context.resources.displayMetrics.density
    private var isSyncingUi = false

    // Tabs & Panels
    private val chipApplyToAll: TextView? = toolbar.findViewById(R.id.chipStudioApplyToAll)
    private val tabTemplates: TextView = toolbar.findViewById(R.id.tabCaptionTemplates)
    private val tabText: TextView = toolbar.findViewById(R.id.tabCaptionText)
    private val tabHighlight: TextView = toolbar.findViewById(R.id.tabCaptionHighlight)
    private val tabBackground: TextView = toolbar.findViewById(R.id.tabCaptionBackground)

    private val panelTemplates: View = toolbar.findViewById(R.id.panelCaptionTemplates)
    private val panelText: View = toolbar.findViewById(R.id.panelCaptionText)
    private val panelHighlight: View = toolbar.findViewById(R.id.panelCaptionHighlight)
    private val panelBackground: View = toolbar.findViewById(R.id.panelCaptionBackground)

    // Display mode chips
    private val chipDisplaySentence: TextView = toolbar.findViewById(R.id.chipDisplaySentence)
    private val chipDisplayThreeWords: TextView = toolbar.findViewById(R.id.chipDisplayThreeWords)
    private val chipDisplayOneWord: TextView = toolbar.findViewById(R.id.chipDisplayOneWord)

    // Case chips
    private val chipCaseNormal: TextView = toolbar.findViewById(R.id.chipQuickCaseNormal)
    private val chipCaseUpper: TextView = toolbar.findViewById(R.id.chipQuickCaseUpper)
    private val chipCaseLower: TextView = toolbar.findViewById(R.id.chipQuickCaseLower)
    private val chipCaseTitle: TextView = toolbar.findViewById(R.id.chipQuickCaseTitle)

    // Text style toggles
    private val chipBold: TextView = toolbar.findViewById(R.id.chipCaptionBold)
    private val chipItalic: TextView = toolbar.findViewById(R.id.chipCaptionItalic)
    private val chipShadow: TextView = toolbar.findViewById(R.id.chipCaptionShadow)
    private val chipGlow: TextView = toolbar.findViewById(R.id.chipCaptionGlow)

    // Highlight mode & animation chips
    private val chipHighlightColor: TextView = toolbar.findViewById(R.id.chipHighlightColor)
    private val chipHighlightPill: TextView = toolbar.findViewById(R.id.chipHighlightPill)
    private val chipHighlightBoth: TextView = toolbar.findViewById(R.id.chipHighlightBoth)
    private val chipHighlightOff: TextView = toolbar.findViewById(R.id.chipHighlightOff)

    private val chipAnimNone: TextView = toolbar.findViewById(R.id.chipAnimNone)
    private val chipAnimPop: TextView = toolbar.findViewById(R.id.chipAnimPop)
    private val chipAnimFade: TextView = toolbar.findViewById(R.id.chipAnimFade)

    // Swatch containers
    private val containerTextColors: LinearLayout = toolbar.findViewById(R.id.containerTextColors)
    private val containerActiveWordColors: LinearLayout = toolbar.findViewById(R.id.containerActiveWordColors)
    private val containerHighlightPillColors: LinearLayout = toolbar.findViewById(R.id.containerHighlightPillColors)
    private val containerBgColors: LinearLayout = toolbar.findViewById(R.id.containerBgColors)

    // Sliders & labels
    private val sliderTextOpacity: Slider = toolbar.findViewById(R.id.sliderTextOpacity)
    private val tvTextOpacityValue: TextView = toolbar.findViewById(R.id.tvTextOpacityValue)
    private val sliderStrokeWidth: Slider = toolbar.findViewById(R.id.sliderStrokeWidth)
    private val tvStrokeWidthValue: TextView = toolbar.findViewById(R.id.tvStrokeWidthValue)

    private val sliderHighlightOpacity: Slider = toolbar.findViewById(R.id.sliderHighlightOpacity)
    private val tvHighlightOpacityValue: TextView = toolbar.findViewById(R.id.tvHighlightOpacityValue)
    private val sliderHighlightRounding: Slider = toolbar.findViewById(R.id.sliderHighlightRounding)
    private val tvHighlightRoundingValue: TextView = toolbar.findViewById(R.id.tvHighlightRoundingValue)
    private val sliderSyncOffset: Slider = toolbar.findViewById(R.id.sliderCaptionSyncOffset)
    private val tvSyncOffsetValue: TextView = toolbar.findViewById(R.id.tvCaptionSyncOffsetValue)

    private val sliderBgOpacity: Slider = toolbar.findViewById(R.id.sliderBgOpacity)
    private val tvBgOpacityValue: TextView = toolbar.findViewById(R.id.tvBgOpacityValue)
    private val sliderBgRounding: Slider = toolbar.findViewById(R.id.sliderBgRounding)
    private val tvBgRoundingValue: TextView = toolbar.findViewById(R.id.tvBgRoundingValue)
    private val sliderBgPadding: Slider = toolbar.findViewById(R.id.sliderBgPadding)
    private val tvBgPaddingValue: TextView = toolbar.findViewById(R.id.tvBgPaddingValue)

    // Template carousel
    private val rvTemplates: RecyclerView = toolbar.findViewById(R.id.rvCaptionTemplates)
    private val templateAdapter = TemplateCarouselAdapter { preset -> applyTemplatePreset(preset) }

    init {
        rvTemplates.layoutManager = LinearLayoutManager(context, LinearLayoutManager.HORIZONTAL, false)
        rvTemplates.adapter = templateAdapter
        templateAdapter.submit(CaptionTemplateCatalog.presets, "classic")

        wireTabs()
        wireDisplayModeChips()
        wireCaseChips()
        wireTextStyleToggles()
        wireHighlightChips()
        wireSliders()
        chipApplyToAll?.setOnClickListener {
            val next = !isApplyToAll()
            onToggleApplyToAll(next)
            syncFromOp(getCurrentSubtitleOp())
        }
    }

    private fun resolveActiveStyle(op: EditOperation.AddSubtitles): CaptionStyleConfig {
        val selIdx = getSelectedCueIndex()
        if (!isApplyToAll() && selIdx != null && selIdx in op.cues.indices) {
            op.cues[selIdx].styleOverride?.let { return it }
        }
        return op.resolvedCaptionStyle()
    }

    fun syncFromOp(subOp: EditOperation.AddSubtitles?) {
        val hasSubs = subOp != null
        toolbar.findViewById<View>(R.id.btnEditCaptionChunks)?.visibility = if (hasSubs) View.VISIBLE else View.GONE
        toolbar.findViewById<View>(R.id.btnChangeSrt)?.visibility = if (hasSubs) View.VISIBLE else View.GONE
        toolbar.findViewById<View>(R.id.btnDeleteSrt)?.visibility = if (hasSubs) View.VISIBLE else View.GONE
        chipApplyToAll?.visibility = if (hasSubs) View.VISIBLE else View.GONE
        chipApplyToAll?.let { chip ->
            val allOn = isApplyToAll()
            chip.text = if (allOn) "Apply to all" else "This caption"
            setChipSelected(chip, allOn)
        }

        if (subOp == null) return
        val style = resolveActiveStyle(subOp)
        isSyncingUi = true
        try {
            templateAdapter.submit(CaptionTemplateCatalog.presets, style.templateId)

            // Display Mode
            setChipSelected(chipDisplaySentence, style.displayMode == CaptionDisplayMode.FULL_SENTENCE)
            setChipSelected(chipDisplayThreeWords, style.displayMode == CaptionDisplayMode.THREE_WORDS)
            setChipSelected(chipDisplayOneWord, style.displayMode == CaptionDisplayMode.WORD_BY_WORD)

            // Text Case
            setChipSelected(chipCaseNormal, style.textCase == CaptionTextCase.NORMAL)
            setChipSelected(chipCaseUpper, style.textCase == CaptionTextCase.UPPERCASE)
            setChipSelected(chipCaseLower, style.textCase == CaptionTextCase.LOWERCASE)
            setChipSelected(chipCaseTitle, style.textCase == CaptionTextCase.TITLE_CASE)

            // Text toggles
            setChipSelected(chipBold, style.isBold)
            setChipSelected(chipItalic, style.isItalic)
            setChipSelected(chipShadow, style.shadowEnabled)
            setChipSelected(chipGlow, style.glowEnabled)

            // Highlight mode & animation
            setChipSelected(chipHighlightColor, style.highlightStyle == CaptionHighlightStyle.TEXT_COLOR)
            setChipSelected(chipHighlightPill, style.highlightStyle == CaptionHighlightStyle.HIGHLIGHT_PILL)
            setChipSelected(chipHighlightBoth, style.highlightStyle == CaptionHighlightStyle.BOTH)
            setChipSelected(chipHighlightOff, style.highlightStyle == CaptionHighlightStyle.NONE)

            setChipSelected(chipAnimNone, style.wordAnimation == CaptionWordAnimation.NONE)
            setChipSelected(chipAnimPop, style.wordAnimation == CaptionWordAnimation.POP)
            setChipSelected(chipAnimFade, style.wordAnimation == CaptionWordAnimation.KARAOKE_FADE)

            // Sliders (step-aligned)
            val textOpPct = ((style.textOpacity * 100f) / 5f).roundToInt() * 5f
            sliderTextOpacity.value = textOpPct.coerceIn(10f, 100f)
            tvTextOpacityValue.text = "${sliderTextOpacity.value.toInt()}%"

            val strokeStep = ((style.strokeWidthDp * 2f).roundToInt() / 2f).coerceIn(0f, 10f)
            sliderStrokeWidth.value = strokeStep
            tvStrokeWidthValue.text = if (strokeStep % 1f == 0f) "${strokeStep.toInt()}" else "$strokeStep"

            val hlOpPct = ((style.highlightOpacity * 100f) / 5f).roundToInt() * 5f
            sliderHighlightOpacity.value = hlOpPct.coerceIn(0f, 100f)
            tvHighlightOpacityValue.text = "${sliderHighlightOpacity.value.toInt()}%"

            sliderHighlightRounding.value = style.highlightCornerRadiusDp.roundToInt().toFloat().coerceIn(0f, 32f)
            tvHighlightRoundingValue.text = "${sliderHighlightRounding.value.toInt()}"

            val syncStep = ((style.syncOffsetMs / 25f).roundToInt() * 25f).coerceIn(-500f, 500f)
            sliderSyncOffset.value = syncStep
            tvSyncOffsetValue.text = formatSyncOffset(syncStep)

            val bgOpPct = ((style.backgroundOpacity * 100f) / 5f).roundToInt() * 5f
            sliderBgOpacity.value = bgOpPct.coerceIn(0f, 100f)
            tvBgOpacityValue.text = "${sliderBgOpacity.value.toInt()}%"

            sliderBgRounding.value = style.backgroundCornerRadiusDp.roundToInt().toFloat().coerceIn(0f, 32f)
            tvBgRoundingValue.text = "${sliderBgRounding.value.toInt()}"

            sliderBgPadding.value = style.backgroundPaddingHorizontalDp.roundToInt().toFloat().coerceIn(0f, 28f)
            tvBgPaddingValue.text = "${sliderBgPadding.value.toInt()}"

            // Swatches
            renderColorSwatches(
                container = containerTextColors,
                selectedHex = style.textColor,
                includeNone = false,
                dialogTitle = "Foreground Text Color"
            ) { hex -> mutateStyleAndCommit { it.copy(textColor = hex) } }

            renderColorSwatches(
                container = containerActiveWordColors,
                selectedHex = style.activeWordColor,
                includeNone = false,
                dialogTitle = "Active Word Text Color"
            ) { hex ->
                mutateStyleAndCommit { cur ->
                    val nextMode = if (cur.highlightStyle == CaptionHighlightStyle.NONE) {
                        CaptionHighlightStyle.TEXT_COLOR
                    } else cur.highlightStyle
                    cur.copy(activeWordColor = hex, highlightStyle = nextMode)
                }
            }

            renderColorSwatches(
                container = containerHighlightPillColors,
                selectedHex = style.highlightColor,
                includeNone = false,
                dialogTitle = "Highlight Pill Color"
            ) { hex ->
                mutateStyleAndCommit { cur ->
                    val nextMode = when (cur.highlightStyle) {
                        CaptionHighlightStyle.NONE, CaptionHighlightStyle.TEXT_COLOR -> CaptionHighlightStyle.BOTH
                        else -> cur.highlightStyle
                    }
                    cur.copy(
                        highlightColor = hex,
                        highlightStyle = nextMode,
                        highlightOpacity = if (cur.highlightOpacity < 0.05f) 1.0f else cur.highlightOpacity
                    )
                }
            }

            renderColorSwatches(
                container = containerBgColors,
                selectedHex = style.backgroundColor,
                includeNone = true,
                dialogTitle = "Background Color"
            ) { hex ->
                mutateStyleAndCommit { cur ->
                    if (hex.equals("none", ignoreCase = true)) {
                        cur.copy(backgroundColor = "none", backgroundOpacity = 0f)
                    } else {
                        cur.copy(
                            backgroundColor = hex,
                            backgroundOpacity = if (cur.backgroundOpacity < 0.05f) 0.65f else cur.backgroundOpacity
                        )
                    }
                }
            }
        } finally {
            isSyncingUi = false
        }
    }

    private fun wireTabs() {
        val tabs = listOf(
            tabTemplates to panelTemplates,
            tabText to panelText,
            tabHighlight to panelHighlight,
            tabBackground to panelBackground
        )
        fun selectTab(activeTab: TextView) {
            for ((tab, panel) in tabs) {
                val active = tab == activeTab
                setChipSelected(tab, active)
                panel.visibility = if (active) View.VISIBLE else View.GONE
            }
        }
        for ((tab, _) in tabs) {
            tab.setOnClickListener { selectTab(tab) }
        }
    }

    private fun wireDisplayModeChips() {
        chipDisplaySentence.setOnClickListener {
            mutateStyleAndCommit { it.copy(displayMode = CaptionDisplayMode.FULL_SENTENCE) }
        }
        chipDisplayThreeWords.setOnClickListener {
            mutateStyleAndCommit { it.copy(displayMode = CaptionDisplayMode.THREE_WORDS) }
        }
        chipDisplayOneWord.setOnClickListener {
            mutateStyleAndCommit { it.copy(displayMode = CaptionDisplayMode.WORD_BY_WORD) }
        }
    }

    private fun wireCaseChips() {
        chipCaseNormal.setOnClickListener { mutateStyleAndCommit { it.copy(textCase = CaptionTextCase.NORMAL) } }
        chipCaseUpper.setOnClickListener { mutateStyleAndCommit { it.copy(textCase = CaptionTextCase.UPPERCASE) } }
        chipCaseLower.setOnClickListener { mutateStyleAndCommit { it.copy(textCase = CaptionTextCase.LOWERCASE) } }
        chipCaseTitle.setOnClickListener { mutateStyleAndCommit { it.copy(textCase = CaptionTextCase.TITLE_CASE) } }
    }

    private fun wireTextStyleToggles() {
        chipBold.setOnClickListener { mutateStyleAndCommit { it.copy(isBold = !it.isBold) } }
        chipItalic.setOnClickListener { mutateStyleAndCommit { it.copy(isItalic = !it.isItalic) } }
        chipShadow.setOnClickListener { mutateStyleAndCommit { it.copy(shadowEnabled = !it.shadowEnabled) } }
        chipGlow.setOnClickListener { mutateStyleAndCommit { it.copy(glowEnabled = !it.glowEnabled) } }
    }

    private fun wireHighlightChips() {
        chipHighlightColor.setOnClickListener {
            mutateStyleAndCommit { it.copy(highlightStyle = CaptionHighlightStyle.TEXT_COLOR) }
        }
        chipHighlightPill.setOnClickListener {
            mutateStyleAndCommit { cur ->
                cur.copy(
                    highlightStyle = CaptionHighlightStyle.HIGHLIGHT_PILL,
                    highlightOpacity = if (cur.highlightOpacity < 0.05f) 1.0f else cur.highlightOpacity
                )
            }
        }
        chipHighlightBoth.setOnClickListener {
            mutateStyleAndCommit { cur ->
                cur.copy(
                    highlightStyle = CaptionHighlightStyle.BOTH,
                    highlightOpacity = if (cur.highlightOpacity < 0.05f) 1.0f else cur.highlightOpacity
                )
            }
        }
        chipHighlightOff.setOnClickListener {
            mutateStyleAndCommit { it.copy(highlightStyle = CaptionHighlightStyle.NONE) }
        }

        chipAnimNone.setOnClickListener { mutateStyleAndCommit { it.copy(wordAnimation = CaptionWordAnimation.NONE) } }
        chipAnimPop.setOnClickListener { mutateStyleAndCommit { it.copy(wordAnimation = CaptionWordAnimation.POP) } }
        chipAnimFade.setOnClickListener { mutateStyleAndCommit { it.copy(wordAnimation = CaptionWordAnimation.KARAOKE_FADE) } }
    }

    private fun wireSliders() {
        bindLiveSlider(sliderTextOpacity, tvTextOpacityValue, { "${it.toInt()}%" }) { style, v ->
            style.copy(textOpacity = (v / 100f).coerceIn(0.1f, 1f))
        }
        bindLiveSlider(sliderStrokeWidth, tvStrokeWidthValue, { if (it % 1f == 0f) "${it.toInt()}" else "$it" }) { style, v ->
            style.copy(strokeWidthDp = v.coerceIn(0f, 10f))
        }
        bindLiveSlider(sliderHighlightOpacity, tvHighlightOpacityValue, { "${it.toInt()}%" }) { style, v ->
            style.copy(highlightOpacity = (v / 100f).coerceIn(0f, 1f))
        }
        bindLiveSlider(sliderHighlightRounding, tvHighlightRoundingValue, { "${it.toInt()}" }) { style, v ->
            style.copy(highlightCornerRadiusDp = v.coerceIn(0f, 32f))
        }
        bindLiveSlider(sliderSyncOffset, tvSyncOffsetValue, { formatSyncOffset(it) }) { style, v ->
            style.copy(syncOffsetMs = v.roundToInt().toLong().coerceIn(-500L, 500L))
        }
        bindLiveSlider(sliderBgOpacity, tvBgOpacityValue, { "${it.toInt()}%" }) { style, v ->
            val nextColor = if (v > 1f && style.backgroundColor.equals("none", ignoreCase = true)) {
                "#000000"
            } else {
                style.backgroundColor
            }
            style.copy(backgroundColor = nextColor, backgroundOpacity = (v / 100f).coerceIn(0f, 1f))
        }
        bindLiveSlider(sliderBgRounding, tvBgRoundingValue, { "${it.toInt()}" }) { style, v ->
            style.copy(backgroundCornerRadiusDp = v.coerceIn(0f, 32f))
        }
        bindLiveSlider(sliderBgPadding, tvBgPaddingValue, { "${it.toInt()}" }) { style, v ->
            style.copy(
                backgroundPaddingHorizontalDp = v.coerceIn(0f, 28f),
                backgroundPaddingVerticalDp = (v * 0.55f).coerceIn(0f, 20f)
            )
        }
    }

    private fun bindLiveSlider(
        slider: Slider,
        valueLabel: TextView,
        format: (Float) -> String,
        transform: (CaptionStyleConfig, Float) -> CaptionStyleConfig
    ) {
        slider.addOnChangeListener { _, value, fromUser ->
            valueLabel.text = format(value)
            if (!fromUser || isSyncingUi) return@addOnChangeListener
            val current = getCurrentSubtitleOp() ?: return@addOnChangeListener
            val updatedStyle = transform(resolveActiveStyle(current), value)
            onPreviewSubtitleOp(applyStyleToOp(current, updatedStyle))
        }
        slider.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: Slider) {}
            override fun onStopTrackingTouch(slider: Slider) {
                val current = getCurrentSubtitleOp() ?: return
                val updatedStyle = transform(resolveActiveStyle(current), slider.value)
                onCommitSubtitleOp(applyStyleToOp(current, updatedStyle))
            }
        })
    }

    private fun formatSyncOffset(value: Float): String {
        val ms = value.roundToInt()
        return if (ms > 0) "+${ms}ms" else "${ms}ms"
    }

    private fun applyTemplatePreset(preset: CaptionTemplatePreset) {
        val current = getCurrentSubtitleOp() ?: return
        val existingOffset = resolveActiveStyle(current).syncOffsetMs
        val updatedOp = applyStyleToOp(
            op = current,
            style = preset.style.copy(syncOffsetMs = existingOffset),
            fontSizeOverride = preset.recommendedFontSize
        )
        onCommitSubtitleOp(updatedOp)
        syncFromOp(updatedOp)
    }

    private fun mutateStyleAndCommit(transform: (CaptionStyleConfig) -> CaptionStyleConfig) {
        val current = getCurrentSubtitleOp() ?: return
        val nextStyle = transform(resolveActiveStyle(current))
        val updatedOp = applyStyleToOp(current, nextStyle)
        onCommitSubtitleOp(updatedOp)
        syncFromOp(updatedOp)
    }

    private fun applyStyleToOp(
        op: EditOperation.AddSubtitles,
        style: CaptionStyleConfig,
        fontSizeOverride: Int? = null
    ): EditOperation.AddSubtitles = CaptionWordTimingEngine.applyStyleToSubtitles(
        op = op,
        selectedCueIndex = getSelectedCueIndex(),
        applyToAll = isApplyToAll(),
        newStyle = style,
        newFontSize = fontSizeOverride
    )

    private fun setChipSelected(view: TextView, selected: Boolean) {
        view.setBackgroundResource(if (selected) R.drawable.bg_ai_chip_active else R.drawable.bg_ai_chip)
        view.setTextColor(
            ContextCompat.getColor(
                context,
                if (selected) R.color.textColor else R.color.iconSecondary
            )
        )
    }

    private fun renderColorSwatches(
        container: LinearLayout,
        selectedHex: String,
        includeNone: Boolean,
        dialogTitle: String,
        onPicked: (String) -> Unit
    ) {
        container.removeAllViews()
        val sizePx = (28 * density).toInt()
        val marginPx = (8 * density).toInt()
        val activeRingColor = ContextCompat.getColor(context, R.color.colorPrimary)
        val idleRingColor = ContextCompat.getColor(context, R.color.outline)

        if (includeNone) {
            val isNoneSelected = selectedHex.equals("none", ignoreCase = true) || selectedHex.isBlank()
            val noneView = TextView(context).apply {
                layoutParams = LinearLayout.LayoutParams(sizePx, sizePx).apply { marginEnd = marginPx }
                gravity = Gravity.CENTER
                text = "∅"
                textSize = 13f
                setTextColor(ContextCompat.getColor(context, R.color.textColor))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor("#1C1C1E"))
                    setStroke((if (isNoneSelected) 2.5f else 1f).let { (it * density).toInt() }, if (isNoneSelected) activeRingColor else idleRingColor)
                }
                setOnClickListener { onPicked("none") }
            }
            container.addView(noneView)
        }

        for (hex in CaptionTemplateCatalog.colorSwatches) {
            val selected = hex.equals(selectedHex, ignoreCase = true)
            val swatch = View(context).apply {
                layoutParams = LinearLayout.LayoutParams(sizePx, sizePx).apply { marginEnd = marginPx }
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(CaptionTemplateRenderer.parseColorSafe(hex, Color.WHITE))
                    setStroke(
                        (if (selected) 2.5f else 1f).let { (it * density).toInt() },
                        if (selected) activeRingColor else idleRingColor
                    )
                }
                setOnClickListener { onPicked(hex) }
            }
            container.addView(swatch)
        }

        // Custom #HEX chip
        val hexChip = TextView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                sizePx
            )
            gravity = Gravity.CENTER
            text = "#HEX"
            textSize = 11f
            setPadding((10 * density).toInt(), 0, (10 * density).toInt(), 0)
            setTextColor(ContextCompat.getColor(context, R.color.textColor))
            setBackgroundResource(R.drawable.bg_ai_chip)
            setOnClickListener {
                showCustomHexDialog(dialogTitle, selectedHex, onPicked)
            }
        }
        container.addView(hexChip)
    }

    private fun showCustomHexDialog(title: String, currentHex: String, onPicked: (String) -> Unit) {
        val pad = (20 * density).toInt()
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        val input = EditText(context).apply {
            hint = "#FF2A6D"
            setText(if (currentHex.startsWith("#")) currentHex else "#")
            setSelection(text.length)
        }
        box.addView(input)

        MaterialAlertDialogBuilder(context)
            .setTitle(title)
            .setView(box)
            .setPositiveButton("Apply") { _, _ ->
                val raw = input.text.toString().trim()
                val normalized = if (raw.startsWith("#")) raw else "#$raw"
                try {
                    Color.parseColor(normalized)
                    onPicked(normalized.uppercase())
                } catch (_: Exception) {
                    Toast.makeText(context, "Invalid hex color (use e.g. #FF2A6D)", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private class TemplateCarouselAdapter(
        private val onSelect: (CaptionTemplatePreset) -> Unit
    ) : RecyclerView.Adapter<TemplateCarouselAdapter.Holder>() {

        private var items: List<CaptionTemplatePreset> = emptyList()
        private var selectedId: String = "classic"

        fun submit(presets: List<CaptionTemplatePreset>, activeId: String) {
            items = presets
            selectedId = activeId
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val v = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_caption_template_card, parent, false)
            return Holder(v)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val preset = items[position]
            val style = preset.style
            val ctx = holder.itemView.context
            val d = ctx.resources.displayMetrics.density

            holder.root.setBackgroundResource(
                if (preset.id == selectedId) R.drawable.bg_ai_chip_active else R.drawable.bg_ai_chip
            )
            holder.tvName.text = preset.name
            holder.tvName.setTextColor(
                ContextCompat.getColor(
                    ctx,
                    if (preset.id == selectedId) R.color.textColor else R.color.iconSecondary
                )
            )

            // Style background box preview
            if (style.hasBackgroundBox()) {
                val bgCol = CaptionTemplateRenderer.applyAlpha(
                    CaptionTemplateRenderer.parseColorSafe(style.backgroundColor, Color.BLACK),
                    style.backgroundOpacity
                )
                holder.previewCaptionBg.background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = (style.backgroundCornerRadiusDp * 0.5f * d)
                    setColor(bgCol)
                }
            } else {
                holder.previewCaptionBg.background = null
            }

            // Word A
            if (preset.previewWordA.isBlank()) {
                holder.tvWordA.visibility = View.GONE
            } else {
                holder.tvWordA.visibility = View.VISIBLE
                holder.tvWordA.text = CaptionWordTimingEngine.applyTextCase(preset.previewWordA, style.textCase)
                holder.tvWordA.setTextColor(
                    CaptionTemplateRenderer.applyAlpha(
                        CaptionTemplateRenderer.parseColorSafe(style.textColor, Color.WHITE),
                        style.textOpacity
                    )
                )
            }

            // Active Word + optional Pill preview
            holder.tvWordActive.text = CaptionWordTimingEngine.applyTextCase(preset.previewWordActive, style.textCase)
            val activeTextCol = if (style.highlightStyle == CaptionHighlightStyle.TEXT_COLOR ||
                style.highlightStyle == CaptionHighlightStyle.BOTH
            ) {
                CaptionTemplateRenderer.parseColorSafe(style.activeWordColor, Color.YELLOW)
            } else {
                CaptionTemplateRenderer.parseColorSafe(style.textColor, Color.WHITE)
            }
            holder.tvWordActive.setTextColor(activeTextCol)

            if (style.highlightStyle == CaptionHighlightStyle.HIGHLIGHT_PILL ||
                style.highlightStyle == CaptionHighlightStyle.BOTH
            ) {
                val pillCol = CaptionTemplateRenderer.applyAlpha(
                    CaptionTemplateRenderer.parseColorSafe(style.highlightColor, Color.MAGENTA),
                    style.highlightOpacity
                )
                holder.tvWordActive.background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = (style.highlightCornerRadiusDp * 0.5f * d)
                    setColor(pillCol)
                }
            } else {
                holder.tvWordActive.background = null
            }

            holder.root.setOnClickListener { onSelect(preset) }
        }

        class Holder(v: View) : RecyclerView.ViewHolder(v) {
            val root: View = v.findViewById(R.id.cardTemplateRoot)
            val previewCaptionBg: View = v.findViewById(R.id.previewCaptionBg)
            val tvWordA: TextView = v.findViewById(R.id.tvPreviewWordA)
            val tvWordActive: TextView = v.findViewById(R.id.tvPreviewWordActive)
            val tvName: TextView = v.findViewById(R.id.tvTemplateName)
        }
    }
}
