package com.tharunbirla.librecuts.ai.controller

import android.content.Context
import android.net.Uri
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.tharunbirla.librecuts.R
import com.tharunbirla.librecuts.ai.agent.AiEditToolExecutor
import com.tharunbirla.librecuts.ai.audio.AudioChunkPreparer
import com.tharunbirla.librecuts.ai.compiler.TimelineCutCompiler
import com.tharunbirla.librecuts.ai.compiler.TimelineTimeMapper
import com.tharunbirla.librecuts.ai.config.AiConfigStore
import com.tharunbirla.librecuts.ai.dsp.SilenceDetector
import com.tharunbirla.librecuts.ai.provider.AiProviderFactory
import com.tharunbirla.librecuts.ai.provider.GeminiResponseParser
import com.tharunbirla.librecuts.ai.ui.AiSettingsDialogHelper
import com.tharunbirla.librecuts.captions.AcousticCaptionAligner
import com.tharunbirla.librecuts.models.EditOperation
import com.tharunbirla.librecuts.models.SubtitleCue
import com.tharunbirla.librecuts.models.SubtitleWord
import com.tharunbirla.librecuts.models.TranscriptDocument
import com.tharunbirla.librecuts.models.TranscriptToken
import com.tharunbirla.librecuts.models.VideoProject
import com.tharunbirla.librecuts.viewmodels.VideoEditingViewModel
import com.tharunbirla.librecuts.viewmodels.applyAiGeneratedSubtitles
import com.tharunbirla.librecuts.viewmodels.updateOperation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

/**
 * CapCut-style interactive AI Captions tab housed under Text & Subtitles.
 * - AI listens to audio and generates chunked captions (`EditOperation.AddSubtitles`).
 * - Clicking any chunk's timestamp seeks the video directly to that moment.
 * - Clicking any chunk's text lets you edit it immediately, syncing preview & SRT export.
 */
class AiCaptionsController(
    private val context: Context,
    private val rootView: View,
    private val scope: CoroutineScope,
    private val viewModel: VideoEditingViewModel,
    private val getSourceDurationMs: () -> Long,
    private val onSeekToTimelineMs: (Long) -> Unit,
    private val onOpenStyleToolbar: () -> Unit,
    private val onLoadingStateChanged: (visible: Boolean, title: String, subtitle: String?) -> Unit,
    private val onClosePanel: () -> Unit
) {
    private val configStore = AiConfigStore(context)

    private val btnClose: ImageButton = rootView.findViewById(R.id.btnCaptionsClose)
    private val btnStyle: ImageButton = rootView.findViewById(R.id.btnCaptionsStyle)
    private val btnGenerate: View = rootView.findViewById(R.id.btnCaptionsGenerate)
    private val rvChunks: RecyclerView = rootView.findViewById(R.id.rvCaptionChunks)
    private val layoutEmpty: View = rootView.findViewById(R.id.layoutCaptionsEmpty)

    private var activeJob: Job? = null
    private var activeCueIndex: Int = -1
    private val adapter = CaptionChunkAdapter(
        onTimestampClick = { cue -> onSeekToTimelineMs(cue.startTimeMs) },
        onTextClick = { index, cue -> showEditChunkDialog(index, cue) },
        onDeleteClick = { index -> deleteChunkAt(index) }
    )

    init {
        rvChunks.layoutManager = LinearLayoutManager(context)
        rvChunks.adapter = adapter

        btnClose.setOnClickListener { onClosePanel() }
        btnStyle.setOnClickListener {
            onClosePanel()
            onOpenStyleToolbar()
        }
        btnGenerate.setOnClickListener { generateCaptionsFromAudio() }
    }

    fun isVisible(): Boolean = rootView.visibility == View.VISIBLE

    fun show() {
        rootView.visibility = View.VISIBLE
        viewModel.project.value?.let { onProjectChanged(it) }
    }

    fun hide() {
        rootView.visibility = View.GONE
    }

    fun cancel() {
        activeJob?.cancel()
        activeJob = null
        onLoadingStateChanged(false, "", null)
    }

    fun onProjectChanged(project: VideoProject) {
        val subOp = project.operations.filterIsInstance<EditOperation.AddSubtitles>().firstOrNull()
        val cues = subOp?.cues.orEmpty()
        adapter.submitCues(cues)
        layoutEmpty.visibility = if (cues.isEmpty()) View.VISIBLE else View.GONE
    }

    fun onPlaybackPositionChanged(globalTimelineMs: Long) {
        if (!isVisible()) return
        val newIdx = adapter.findIndexAt(globalTimelineMs)
        if (newIdx != activeCueIndex) {
            activeCueIndex = newIdx
            adapter.setActiveIndex(newIdx)
            if (newIdx >= 0) {
                rvChunks.smoothScrollToPosition(newIdx)
            }
        }
    }

    private fun generateCaptionsFromAudio() {
        val project = viewModel.project.value ?: return

        if (!configStore.hasAiConfigured() && configStore.sttApiKey.isBlank()) {
            Toast.makeText(context, "Configure AI Provider or Transcription Engine in App Settings", Toast.LENGTH_LONG).show()
            return
        }

        AiSettingsDialogHelper.ensureCloudConsent(context, configStore, "AI Captions") {
            cancel()
            activeJob = scope.launch {
                var chunksToClean: List<com.tharunbirla.librecuts.ai.audio.PreparedAudioChunk> = emptyList()
                try {
                    setProgress(true, "Generating captions…", "Extracting audio & speech envelope")
                    val sourceDurMs = getSourceDurationMs().takeIf { it > 0L } ?: 120_000L
                    val isWhisper = AiProviderFactory.isWhisperBasedStt(configStore)

                    // Single-pass PCM (for 10ms acoustic alignment) + compact MP3
                    // Whisper keeps accurate +-30ms word sync on 90-120s chunks; Gemini uses shorter 26-35s chunks to prevent drift
                    val bundle = AudioChunkPreparer.analyzeAndPrepareSinglePass(
                        context = context,
                        sourceUri = project.sourceUri,
                        knownDurationMs = sourceDurMs,
                        thresholdDb = configStore.defaultSilenceThresholdDb,
                        minSilenceMs = configStore.defaultMinSilenceMs,
                        targetChunkMs = if (isWhisper) 90_000L else 26_000L,
                        maxChunkMs = if (isWhisper) 120_000L else 35_000L
                    ).getOrElse { err ->
                        withContext(Dispatchers.Main) {
                            Toast.makeText(context, err.message ?: "Audio prep failed", Toast.LENGTH_LONG).show()
                        }
                        return@launch
                    }
                    chunksToClean = bundle.chunks

                    // Parallel transcription with exact word-level timings (Whisper / Gemini Transcribe 1)
                    setProgress(true, "Generating captions…", "Listening & aligning words")
                    val client = AiProviderFactory.create(configStore)
                    val results = bundle.chunks.map { chunk ->
                        async(Dispatchers.IO) {
                            client.generateCaptionsForChunk(chunk)
                        }
                    }.awaitAll()

                    val rawSourceCues = mutableListOf<SubtitleCue>()
                    for (r in results) {
                        val parsed = r.getOrElse { err ->
                            withContext(Dispatchers.Main) {
                                Toast.makeText(context, err.message ?: "Caption generation failed", Toast.LENGTH_LONG).show()
                            }
                            return@launch
                        }
                        rawSourceCues.addAll(parsed)
                    }

                    // Snap phrase cues lacking exact word timestamps onto 10ms vocal energy (preserves exact Whisper / Gemini Transcribe 1 words)
                    val alignedSourceCues = AcousticCaptionAligner.alignCuesToEnvelope(
                        cues = rawSourceCues,
                        envelope = bundle.analysis.envelope
                    )

                    // Remap source-time cues AND per-word timings to current edited timeline segments
                    val kept = TimelineCutCompiler.extractKeptSegmentsForSource(project, sourceDurMs)
                    val mapper = TimelineTimeMapper(kept)
                    val timelineCues = alignedSourceCues
                        .sortedBy { it.startTimeMs }
                        .mapNotNull { cue ->
                            val mappedWords = cue.words?.mapNotNull { w ->
                                val wMid = (w.startTimeMs + w.endTimeMs) / 2L
                                val mMid = mapper.sourceToTimeline(wMid) ?: return@mapNotNull null
                                val ws = mapper.sourceToTimeline(w.startTimeMs)
                                    ?: (mMid - (w.endTimeMs - w.startTimeMs) / 2L).coerceAtLeast(0L)
                                val we = (mapper.sourceToTimeline(w.endTimeMs)
                                    ?: (mMid + (w.endTimeMs - w.startTimeMs) / 2L))
                                    .coerceAtLeast(ws + 40L)
                                SubtitleWord(w.text, ws, we)
                            }?.takeIf { it.isNotEmpty() }

                            if (mappedWords != null) {
                                val start = mappedWords.first().startTimeMs
                                val end = mappedWords.last().endTimeMs.coerceAtLeast(start + 120L)
                                SubtitleCue(start, end, mappedWords.joinToString(" ") { it.text }, mappedWords)
                            } else {
                                val mid = (cue.startTimeMs + cue.endTimeMs) / 2L
                                val mappedMid = mapper.sourceToTimeline(mid) ?: return@mapNotNull null
                                val start = mapper.sourceToTimeline(cue.startTimeMs)
                                    ?: (mappedMid - (cue.endTimeMs - cue.startTimeMs) / 2L).coerceAtLeast(0L)
                                val end = (mapper.sourceToTimeline(cue.endTimeMs)
                                    ?: (mappedMid + (cue.endTimeMs - cue.startTimeMs) / 2L))
                                    .coerceAtLeast(start + 200L)
                                SubtitleCue(start, end, cue.text)
                            }
                        }
                        .toMutableList()

                    for (i in 0 until timelineCues.size - 1) {
                        if (timelineCues[i].endTimeMs > timelineCues[i + 1].startTimeMs) {
                            val clampedEnd = timelineCues[i + 1].startTimeMs.coerceAtLeast(timelineCues[i].startTimeMs + 40L)
                            val clampedWords = timelineCues[i].words?.map { w ->
                                val ws = w.startTimeMs.coerceAtMost(clampedEnd - 20L).coerceAtLeast(timelineCues[i].startTimeMs)
                                val we = w.endTimeMs.coerceIn(ws + 20L, clampedEnd)
                                w.copy(startTimeMs = ws, endTimeMs = we)
                            }
                            timelineCues[i] = timelineCues[i].copy(endTimeMs = clampedEnd, words = clampedWords)
                        }
                    }

                    val srtContent = TimelineTimeMapper.formatSrt(timelineCues)
                    val srtDir = File(context.filesDir, "ai_subtitles").apply { mkdirs() }
                    val srtFile = File(srtDir, "ai_captions_${System.currentTimeMillis()}.srt")
                    srtFile.writeText(srtContent)

                    val syncedWordsCount = timelineCues.count { !it.words.isNullOrEmpty() }
                    withContext(Dispatchers.Main) {
                        viewModel.applyAiGeneratedSubtitles(
                            subtitlesUri = Uri.fromFile(srtFile),
                            srtContent = srtContent,
                            cues = timelineCues
                        )
                        val suffix = if (syncedWordsCount == timelineCues.size && timelineCues.isNotEmpty()) {
                            " (word-synced)"
                        } else ""
                        Toast.makeText(context, "${timelineCues.size} captions placed on timeline$suffix", Toast.LENGTH_SHORT).show()
                        // CapCut-style: return straight to the live timeline so the new Caption Track is immediately editable
                        onClosePanel()
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Throwable) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(context, e.message ?: "Caption generation failed", Toast.LENGTH_LONG).show()
                    }
                } finally {
                    AudioChunkPreparer.cleanupChunks(chunksToClean)
                    withContext(Dispatchers.Main) { setProgress(false) }
                }
            }
        }
    }

    private fun showEditChunkDialog(index: Int, cue: SubtitleCue) {
        onSeekToTimelineMs(cue.startTimeMs)
        val pad = (20 * context.resources.displayMetrics.density).toInt()
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        val input = EditText(context).apply {
            setText(cue.text)
            setSelection(text.length)
        }
        box.addView(input)

        MaterialAlertDialogBuilder(context)
            .setTitle("${formatTime(cue.startTimeMs)} – ${formatTime(cue.endTimeMs)}")
            .setView(box)
            .setPositiveButton("Save") { _, _ ->
                val newText = input.text.toString().trim()
                if (newText.isEmpty()) {
                    deleteChunkAt(index)
                } else {
                    updateCues { list ->
                        if (index in list.indices) {
                            val existing = list[index]
                            val oldWords = existing.words
                            val newTokens = newText.split(Regex("\\s+")).filter { it.isNotEmpty() }
                            val updatedWords = if (!oldWords.isNullOrEmpty() && oldWords.size == newTokens.size) {
                                oldWords.mapIndexed { wi, w -> w.copy(text = newTokens[wi]) }
                            } else {
                                null
                            }
                            list[index] = existing.copy(text = newText, words = updatedWords)
                        }
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun deleteChunkAt(index: Int) {
        updateCues { list ->
            if (index in list.indices) list.removeAt(index)
        }
    }

    private fun updateCues(mutator: (MutableList<SubtitleCue>) -> Unit) {
        val project = viewModel.project.value ?: return
        val subOp = project.operations.filterIsInstance<EditOperation.AddSubtitles>().firstOrNull() ?: return
        val updated = subOp.cues.toMutableList().also(mutator)
        val newSrt = TimelineTimeMapper.formatSrt(updated)

        // Persist updated SRT file so export matches edited captions
        val srtDir = File(context.filesDir, "ai_subtitles").apply { mkdirs() }
        val srtFile = File(srtDir, "edited_captions_${System.currentTimeMillis()}.srt")
        srtFile.writeText(newSrt)

        viewModel.updateOperation(
            subOp.copy(
                subtitlesUri = Uri.fromFile(srtFile),
                srtContent = newSrt,
                cues = updated
            )
        )
    }

    private suspend fun setProgress(visible: Boolean, title: String = "", subtitle: String? = null) {
        withContext(Dispatchers.Main) {
            onLoadingStateChanged(visible, title, subtitle)
        }
    }

    private fun formatTime(ms: Long): String {
        val s = (ms / 1000L).coerceAtLeast(0L)
        return String.format(Locale.US, "%d:%02d", s / 60L, s % 60L)
    }

    private inner class CaptionChunkAdapter(
        private val onTimestampClick: (SubtitleCue) -> Unit,
        private val onTextClick: (Int, SubtitleCue) -> Unit,
        private val onDeleteClick: (Int) -> Unit
    ) : RecyclerView.Adapter<CaptionChunkAdapter.VH>() {

        private var cues: List<SubtitleCue> = emptyList()
        private var activeIndex: Int = -1

        fun submitCues(newCues: List<SubtitleCue>) {
            cues = newCues
            notifyDataSetChanged()
        }

        fun setActiveIndex(idx: Int) {
            val prev = activeIndex
            activeIndex = idx
            if (prev in cues.indices) notifyItemChanged(prev)
            if (idx in cues.indices) notifyItemChanged(idx)
        }

        fun findIndexAt(ms: Long): Int = cues.indexOfFirst { ms in it.startTimeMs..it.endTimeMs }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_caption_chunk, parent, false)
            return VH(v)
        }

        override fun getItemCount(): Int = cues.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val cue = cues[position]
            val isActive = position == activeIndex
            holder.root.setBackgroundResource(if (isActive) R.drawable.bg_ai_chip_active else R.drawable.bg_ai_chip)
            holder.tvTime.text = "${formatTime(cue.startTimeMs)}–${formatTime(cue.endTimeMs)}"
            holder.tvText.text = cue.text

            holder.tvTime.setOnClickListener { onTimestampClick(cue) }
            holder.tvText.setOnClickListener { onTextClick(position, cue) }
            holder.btnDelete.setOnClickListener { onDeleteClick(position) }
        }

        inner class VH(view: View) : RecyclerView.ViewHolder(view) {
            val root: View = view.findViewById(R.id.captionChunkRoot)
            val tvTime: TextView = view.findViewById(R.id.tvCaptionTimestamp)
            val tvText: TextView = view.findViewById(R.id.tvCaptionChunkText)
            val btnDelete: ImageButton = view.findViewById(R.id.btnDeleteCaptionChunk)
        }
    }
}
