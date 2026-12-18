package com.tharunbirla.librecuts.ai.controller

import android.content.Context
import android.graphics.Color
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextPaint
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.text.style.ForegroundColorSpan
import android.util.Log
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import com.tharunbirla.librecuts.R
import com.tharunbirla.librecuts.ai.agent.AiEditToolExecutor
import com.tharunbirla.librecuts.ai.agent.HighlightSpan
import com.tharunbirla.librecuts.ai.audio.AudioChunkPreparer
import com.tharunbirla.librecuts.ai.compiler.TimelineCutCompiler
import com.tharunbirla.librecuts.ai.compiler.TimelineTimeMapper
import com.tharunbirla.librecuts.ai.config.AiConfigStore
import com.tharunbirla.librecuts.ai.dsp.AudioEnergyEnvelope
import com.tharunbirla.librecuts.ai.dsp.BoundarySnapper
import com.tharunbirla.librecuts.ai.dsp.SilenceDetector
import com.tharunbirla.librecuts.ai.provider.AiProviderFactory
import com.tharunbirla.librecuts.ai.provider.GeminiResponseParser
import com.tharunbirla.librecuts.ai.ui.AiSettingsDialogHelper
import com.tharunbirla.librecuts.models.TimeRange
import com.tharunbirla.librecuts.models.TranscriptDocument
import com.tharunbirla.librecuts.models.TranscriptIssueTag
import com.tharunbirla.librecuts.models.TranscriptToken
import com.tharunbirla.librecuts.models.TranscriptTokenKind
import com.tharunbirla.librecuts.models.VideoProject
import com.tharunbirla.librecuts.viewmodels.VideoEditingViewModel
import com.tharunbirla.librecuts.viewmodels.applyAiTranscriptCuts
import com.tharunbirla.librecuts.viewmodels.updateTranscriptOnly
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * Direct timeline-integrated AI controller:
 * - Cuts silences, fillers, and retakes directly on the video track (1-tap Undo).
 * - Uses LibreCuts' native Lottie loading modal (same modal as Reverse).
 * - Powers natural-language cuts, highlights, and Q&A with clickable timestamps.
 */
class AiTranscriptController(
    private val context: Context,
    private val rootView: View,
    private val scope: CoroutineScope,
    private val viewModel: VideoEditingViewModel,
    private val getSourceDurationMs: () -> Long,
    private val onSeekToTimelineMs: (Long) -> Unit,
    private val onLoadingStateChanged: (visible: Boolean, title: String, subtitle: String?) -> Unit,
    private val onClosePanel: () -> Unit
) {
    private val TAG = "AiTranscriptController"
    private val configStore = AiConfigStore(context)

    private val btnCloseDock: ImageButton = rootView.findViewById(R.id.btnAiCloseDock)
    private val chipSilences: TextView = rootView.findViewById(R.id.chipAiSilences)
    private val chipFillers: TextView = rootView.findViewById(R.id.chipAiFillers)
    private val chipFalseStarts: TextView = rootView.findViewById(R.id.chipAiFalseStarts)
    private val btnHighlight: TextView = rootView.findViewById(R.id.btnAiHighlight)

    private val etPrompt: EditText = rootView.findViewById(R.id.etAiPrompt)
    private val btnSendPrompt: ImageButton = rootView.findViewById(R.id.btnAiSendPrompt)

    private val layoutReplyCard: View = rootView.findViewById(R.id.layoutAiReplyCard)
    private val tvReplyText: TextView = rootView.findViewById(R.id.tvAiReplyText)
    private val btnReplyAction: TextView = rootView.findViewById(R.id.btnAiReplyAction)
    private val btnReplyDismiss: TextView = rootView.findViewById(R.id.btnAiReplyDismiss)

    private var activeJob: Job? = null
    private var currentEnvelope: AudioEnergyEnvelope? = null
    private var workingTranscript: TranscriptDocument? = null
    private var activeHighlights: List<HighlightSpan> = emptyList()
    private var targetClipIndex: Int? = null
    private var targetClipSourceRange: TimeRange? = null
    private var replyActionCallback: (() -> Unit)? = null
    private var isInternalProjectUpdate: Boolean = false

    init {
        tvReplyText.movementMethod = LinkMovementMethod.getInstance()
        tvReplyText.highlightColor = Color.TRANSPARENT
        setupListeners()
    }

    fun isVisible(): Boolean = rootView.visibility == View.VISIBLE

    fun setTargetClipScope(clipIndex: Int?, sourceRange: TimeRange?) {
        targetClipIndex = clipIndex
        targetClipSourceRange = sourceRange
        etPrompt.hint = if (clipIndex != null) {
            "Edit Clip #${clipIndex + 1} with AI…"
        } else {
            "Ask, cut, or highlight…"
        }
        updateChipStates()
    }

    fun show() {
        rootView.visibility = View.VISIBLE
        viewModel.project.value?.let { onProjectChanged(it) }
    }

    fun hide() {
        rootView.visibility = View.GONE
    }

    fun cancelActiveJob() {
        activeJob?.cancel()
        activeJob = null
        onLoadingStateChanged(false, "", null)
    }

    fun onProjectChanged(project: VideoProject) {
        if (isInternalProjectUpdate) return
        val persisted = project.transcript
        if (persisted != null) {
            workingTranscript = TimelineCutCompiler.syncTranscriptWithProject(persisted, project)
        } else if (workingTranscript != null && workingTranscript?.sourceUri == project.sourceUri) {
            workingTranscript = TimelineCutCompiler.syncTranscriptWithProject(workingTranscript!!, project)
        } else {
            workingTranscript = null
            activeHighlights = emptyList()
        }
        updateChipStates()
    }

    private fun setupListeners() {
        btnCloseDock.setOnClickListener { onClosePanel() }

        chipSilences.setOnClickListener { cutSilencesDirectly() }

        chipFillers.setOnClickListener {
            ensureAiScanThen {
                cutCategoryDirectly(setOf(TranscriptIssueTag.FILLER), "Cut Fillers")
            }
        }

        chipFalseStarts.setOnClickListener {
            ensureAiScanThen {
                cutCategoryDirectly(
                    setOf(TranscriptIssueTag.FALSE_START, TranscriptIssueTag.REPEATED_TAKE),
                    "Cut Retakes"
                )
            }
        }

        btnHighlight.setOnClickListener {
            submitPrompt("Find and highlight the 3 strongest moments with [M:SS] timestamps.")
        }

        btnReplyAction.setOnClickListener { replyActionCallback?.invoke() }
        btnReplyDismiss.setOnClickListener { dismissReplyBanner() }

        btnSendPrompt.setOnClickListener { submitPrompt(etPrompt.text.toString()) }
        etPrompt.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                submitPrompt(etPrompt.text.toString())
                true
            } else false
        }
    }

    /**
     * Detects silences offline and immediately cuts them directly on the video timeline (1-tap Undo).
     */
    private fun cutSilencesDirectly() {
        val project = viewModel.project.value ?: return
        val existingDoc = workingTranscript
        if (existingDoc != null && existingDoc.tokens.any { it.issueTag == TranscriptIssueTag.SILENCE }) {
            cutCategoryDirectly(setOf(TranscriptIssueTag.SILENCE), "Cut Silences")
            return
        }

        cancelActiveJob()
        activeJob = scope.launch {
            try {
                setLoading(true, "Cutting silences…", "Analyzing audio")
                val analysis = SilenceDetector.analyzeAudio(
                    context = context,
                    sourceUri = project.sourceUri,
                    thresholdDb = configStore.defaultSilenceThresholdDb,
                    minSilenceMs = configStore.defaultMinSilenceMs
                ).getOrElse { err ->
                    withContext(Dispatchers.Main) {
                        Toast.makeText(context, err.message ?: "Silence analysis failed", Toast.LENGTH_LONG).show()
                    }
                    return@launch
                }

                currentEnvelope = analysis.envelope
                val durMs = getSourceDurationMs().takeIf { it > 0L } ?: analysis.envelope.totalDurationMs
                val tokens = GeminiResponseParser.buildOfflineSilenceTranscript(
                    silenceIntervals = analysis.silenceIntervals,
                    speechIslands = analysis.speechIslands
                ).map { tok ->
                    val inScope = isTokenInTargetScope(tok)
                    if (inScope && tok.kind == TranscriptTokenKind.SILENCE) tok.copy(isDeleted = true) else tok
                }

                val doc = TranscriptDocument(
                    sourceUri = project.sourceUri,
                    sourceDurationMs = durMs,
                    tokens = tokens,
                    silenceThresholdDb = configStore.defaultSilenceThresholdDb,
                    minSilenceMs = configStore.defaultMinSilenceMs,
                    paddingMs = configStore.defaultPaddingMs,
                    hasAiAnalysis = false
                )

                withContext(Dispatchers.Main) {
                    if (analysis.silenceIntervals.isEmpty()) {
                        Toast.makeText(context, "No silences found", Toast.LENGTH_SHORT).show()
                    } else {
                        workingTranscript = doc
                        applyDocCutsToTimeline(doc, "Cut Silences")
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Throwable) {
                Log.e(TAG, "Offline silence cut failed", e)
                withContext(Dispatchers.Main) {
                    Toast.makeText(context, e.message ?: "Silence cut failed", Toast.LENGTH_LONG).show()
                }
            } finally {
                withContext(Dispatchers.Main) { setLoading(false) }
            }
        }
    }

    private fun ensureAiScanThen(onReady: () -> Unit) {
        val doc = workingTranscript
        if (doc != null && doc.hasAiAnalysis) {
            onReady()
            return
        }
        runFullGeminiAnalysis(afterScan = onReady)
    }

    private fun runFullGeminiAnalysis(afterScan: (() -> Unit)? = null) {
        val project = viewModel.project.value ?: return
        if (!configStore.hasAiConfigured()) {
            Toast.makeText(context, "Configure your AI Provider in App Settings", Toast.LENGTH_LONG).show()
            return
        }

        AiSettingsDialogHelper.ensureCloudConsent(context, configStore, configStore.activeProviderSummary()) {
            cancelActiveJob()
            activeJob = scope.launch {
                var chunksToClean: List<com.tharunbirla.librecuts.ai.audio.PreparedAudioChunk> = emptyList()
                try {
                    setLoading(true, "AI analyzing video…", "Extracting audio")
                    val bundle = AudioChunkPreparer.analyzeAndPrepareSinglePass(
                        context = context,
                        sourceUri = project.sourceUri,
                        knownDurationMs = getSourceDurationMs(),
                        thresholdDb = configStore.defaultSilenceThresholdDb,
                        minSilenceMs = configStore.defaultMinSilenceMs
                    ).getOrElse { err ->
                        withContext(Dispatchers.Main) {
                            Toast.makeText(context, err.message ?: "Audio prep failed", Toast.LENGTH_LONG).show()
                        }
                        return@launch
                    }

                    val analysis = bundle.analysis
                    val chunks = bundle.chunks
                    currentEnvelope = analysis.envelope
                    val sourceDurMs = getSourceDurationMs().takeIf { it > 0L } ?: analysis.envelope.totalDurationMs
                    chunksToClean = chunks

                    // Process chunks in parallel for 3-4x faster analysis
                    setLoading(true, "AI analyzing video…", "Processing ${chunks.size} audio part(s)")
                    val client = AiProviderFactory.create(configStore)
                    val results = chunks.mapIndexed { idx, chunk ->
                        async(Dispatchers.IO) {
                            client.analyzeAudioChunk(chunk, idx, chunks.size)
                        }
                    }.awaitAll()

                    val allWords = mutableListOf<TranscriptToken>()
                    for (r in results) {
                        val parsed = r.getOrElse { err ->
                            withContext(Dispatchers.Main) {
                                Toast.makeText(context, err.message ?: "AI scan failed", Toast.LENGTH_LONG).show()
                            }
                            return@launch
                        }
                        allWords.addAll(parsed.words)
                    }

                    val merged = GeminiResponseParser.mergeWordsAndSilences(allWords, analysis.silenceIntervals)
                    val synced = TimelineCutCompiler.syncTranscriptWithProject(
                        TranscriptDocument(
                            sourceUri = project.sourceUri,
                            sourceDurationMs = sourceDurMs,
                            tokens = merged,
                            silenceThresholdDb = configStore.defaultSilenceThresholdDb,
                            minSilenceMs = configStore.defaultMinSilenceMs,
                            paddingMs = configStore.defaultPaddingMs,
                            hasAiAnalysis = true
                        ),
                        project
                    )

                    withContext(Dispatchers.Main) {
                        workingTranscript = synced
                        isInternalProjectUpdate = true
                        viewModel.updateTranscriptOnly(synced)
                        isInternalProjectUpdate = false
                        updateChipStates()
                        afterScan?.invoke()
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Throwable) {
                    Log.e(TAG, "AI analysis failed", e)
                    withContext(Dispatchers.Main) {
                        Toast.makeText(context, e.message ?: "AI scan failed", Toast.LENGTH_LONG).show()
                    }
                } finally {
                    AudioChunkPreparer.cleanupChunks(chunksToClean)
                    withContext(Dispatchers.Main) { setLoading(false) }
                }
            }
        }
    }

    private fun isTokenInTargetScope(tok: TranscriptToken): Boolean {
        val range = targetClipSourceRange ?: return true
        return tok.midpointMs in range.startMs..range.endMs
    }

    private fun cutCategoryDirectly(tags: Set<TranscriptIssueTag>, label: String) {
        val doc = workingTranscript ?: return
        val matching = doc.tokens.filter { it.issueTag in tags && !it.isDeleted && isTokenInTargetScope(it) }
        if (matching.isEmpty()) {
            Toast.makeText(context, "None found", Toast.LENGTH_SHORT).show()
            return
        }
        val updated = doc.copy(
            tokens = doc.tokens.map { tok ->
                if (tok.issueTag in tags && isTokenInTargetScope(tok)) tok.copy(isDeleted = true) else tok
            }
        )
        workingTranscript = updated
        applyDocCutsToTimeline(updated, label)
    }

    private fun applyDocCutsToTimeline(doc: TranscriptDocument, description: String) {
        val plan = TimelineCutCompiler.compileFromTranscript(
            document = doc,
            envelope = currentEnvelope,
            snapConfig = BoundarySnapper.SnapConfig(
                preSpeechPaddingMs = doc.paddingMs,
                postSpeechPaddingMs = doc.paddingMs,
                speechThresholdDb = doc.silenceThresholdDb
            )
        )
        isInternalProjectUpdate = true
        viewModel.applyAiTranscriptCuts(plan, doc, doc.sourceDurationMs, description)
        isInternalProjectUpdate = false
        updateChipStates()
        val savedSec = plan.totalRemovedMs / 1000.0
        Toast.makeText(
            context,
            String.format(Locale.US, "%s applied (-%.1fs) • Undo anytime", description, savedSec),
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun submitPrompt(rawPrompt: String) {
        val prompt = rawPrompt.trim()
        if (prompt.isEmpty()) return
        ensureAiScanThen {
            val doc = workingTranscript ?: return@ensureAiScanThen
            etPrompt.setText("")
            cancelActiveJob()
            activeJob = scope.launch {
                try {
                    val clipIdx = targetClipIndex
                    val scopedPrompt = if (clipIdx != null && targetClipSourceRange != null) {
                        val r = targetClipSourceRange!!
                        "Focus ONLY on Clip #${clipIdx + 1} (${r.startMs}ms to ${r.endMs}ms in source time) and leave tokens outside that range untouched. Request: $prompt"
                    } else {
                        prompt
                    }
                    setLoading(true, "AI editing…", prompt.take(40))
                    val compiledNow = TimelineCutCompiler.compileFromTranscript(doc, currentEnvelope)
                    val res = AiProviderFactory.create(configStore).planPromptEdits(
                        userPrompt = scopedPrompt,
                        transcript = doc,
                        currentEditedDurationMs = compiledNow.editedDurationMs
                    )
                    withContext(Dispatchers.Main) {
                        res.fold(
                            onSuccess = { proposal ->
                                val preview = AiEditToolExecutor.buildPreview(proposal, doc, currentEnvelope)
                                if (preview.highlights.isNotEmpty()) {
                                    activeHighlights = preview.highlights
                                    viewModel.project.value?.let { project ->
                                        val kept = TimelineCutCompiler.extractKeptSegmentsForSource(project, doc.sourceDurationMs)
                                        val mapper = TimelineTimeMapper(kept)
                                        val firstTl = mapper.sourceToNearestTimeline(preview.highlights.first().sourceStartMs)
                                        onSeekToTimelineMs(firstTl)
                                    }
                                }

                                if (preview.hasActionableEdits) {
                                    showReplyBanner(
                                        text = proposal.summary,
                                        actionLabel = "Apply",
                                        onAction = {
                                            isInternalProjectUpdate = true
                                            val note = AiEditToolExecutor.applyPreviewedProposal(
                                                context = context,
                                                viewModel = viewModel,
                                                preview = preview,
                                                envelope = currentEnvelope
                                            )
                                            workingTranscript = preview.previewTranscript
                                            isInternalProjectUpdate = false
                                            dismissReplyBanner()
                                            updateChipStates()
                                            Toast.makeText(context, note, Toast.LENGTH_SHORT).show()
                                        }
                                    )
                                } else if (preview.highlights.isNotEmpty()) {
                                    val project = viewModel.project.value
                                    val kept = if (project != null) {
                                        TimelineCutCompiler.extractKeptSegmentsForSource(project, doc.sourceDurationMs)
                                    } else emptyList()
                                    val mapper = TimelineTimeMapper(kept)
                                    val stamps = preview.highlights.joinToString("  ") { h ->
                                        val t = mapper.sourceToNearestTimeline(h.sourceStartMs)
                                        "[${formatShortTime(t)}] ${h.label}"
                                    }
                                    showReplyBanner(
                                        text = stamps,
                                        actionLabel = "Keep Only",
                                        onAction = { keepOnlyActiveHighlights() }
                                    )
                                } else {
                                    showReplyBanner(text = proposal.summary, actionLabel = null)
                                }
                            },
                            onFailure = { err ->
                                Toast.makeText(context, err.message ?: "AI request failed", Toast.LENGTH_LONG).show()
                            }
                        )
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Throwable) {
                    Log.e(TAG, "AI prompt failed", e)
                    withContext(Dispatchers.Main) {
                        Toast.makeText(context, e.message ?: "AI prompt failed", Toast.LENGTH_LONG).show()
                    }
                } finally {
                    withContext(Dispatchers.Main) { setLoading(false) }
                }
            }
        }
    }

    private fun keepOnlyActiveHighlights() {
        val doc = workingTranscript ?: return
        if (activeHighlights.isEmpty()) return
        val keptRanges = activeHighlights.map { TimeRange(it.sourceStartMs, it.sourceEndMs) }
        val updatedDoc = doc.copy(
            tokens = doc.tokens.map { tok ->
                val insideHighlight = keptRanges.any { tok.midpointMs in it.startMs..it.endMs }
                tok.copy(isDeleted = !insideHighlight)
            }
        )
        workingTranscript = updatedDoc
        applyDocCutsToTimeline(updatedDoc, "AI Highlights")
        activeHighlights = emptyList()
        dismissReplyBanner()
    }

    private fun updateChipStates() {
        val doc = workingTranscript
        val silRemaining = doc?.tokens?.count { it.issueTag == TranscriptIssueTag.SILENCE && !it.isDeleted && isTokenInTargetScope(it) } ?: 0
        val filRemaining = doc?.tokens?.count { it.issueTag == TranscriptIssueTag.FILLER && !it.isDeleted && isTokenInTargetScope(it) } ?: 0
        val retRemaining = doc?.tokens?.count {
            (it.issueTag == TranscriptIssueTag.FALSE_START || it.issueTag == TranscriptIssueTag.REPEATED_TAKE) &&
                !it.isDeleted && isTokenInTargetScope(it)
        } ?: 0

        chipSilences.text = if (silRemaining > 0) "Cut Silences ($silRemaining)" else "Cut Silences"
        chipFillers.text = if (filRemaining > 0) "Cut Fillers ($filRemaining)" else "Cut Fillers"
        chipFalseStarts.text = if (retRemaining > 0) "Cut Retakes ($retRemaining)" else "Cut Retakes"
    }

    private fun showReplyBanner(text: String, actionLabel: String?, onAction: (() -> Unit)? = null) {
        val ssb = SpannableStringBuilder(text)
        val regex = Regex("\\[?(\\d{1,2}):(\\d{2})\\]?")
        for (match in regex.findAll(text)) {
            val mins = match.groupValues[1].toLongOrNull() ?: continue
            val secs = match.groupValues[2].toLongOrNull() ?: continue
            val targetMs = (mins * 60L + secs) * 1000L
            val span = object : ClickableSpan() {
                override fun onClick(widget: View) {
                    onSeekToTimelineMs(targetMs)
                    rootView.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                }

                override fun updateDrawState(ds: TextPaint) {
                    ds.isUnderlineText = true
                }
            }
            ssb.setSpan(span, match.range.first, match.range.last + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            ssb.setSpan(
                ForegroundColorSpan(Color.parseColor("#00E5FF")),
                match.range.first,
                match.range.last + 1,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }

        tvReplyText.text = ssb
        if (!actionLabel.isNullOrBlank() && onAction != null) {
            btnReplyAction.text = actionLabel
            btnReplyAction.visibility = View.VISIBLE
            replyActionCallback = onAction
        } else {
            btnReplyAction.visibility = View.GONE
            replyActionCallback = null
        }
        layoutReplyCard.visibility = View.VISIBLE
    }

    private fun dismissReplyBanner() {
        replyActionCallback = null
        layoutReplyCard.visibility = View.GONE
    }

    private suspend fun setLoading(visible: Boolean, title: String = "", subtitle: String? = null) {
        withContext(Dispatchers.Main) {
            onLoadingStateChanged(visible, title, subtitle)
        }
    }

    private fun formatShortTime(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        return String.format(Locale.US, "%d:%02d", totalSec / 60L, totalSec % 60L)
    }
}
