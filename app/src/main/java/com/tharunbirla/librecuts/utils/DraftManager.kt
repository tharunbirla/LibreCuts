package com.tharunbirla.librecuts.utils

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.Log
import com.google.gson.Gson
import com.tharunbirla.librecuts.models.EditOperation
import com.tharunbirla.librecuts.models.EditRecipe
import com.tharunbirla.librecuts.models.VideoProject
import java.io.File
import java.io.FileOutputStream

data class DraftMeta(
    val draftId: String,
    val title: String,
    val sourceUriString: String,
    val lastModifiedAt: Long,
    val durationMs: Long,
    val editCount: Int,
    val thumbnailPath: String? = null
)

/**
 * CapCut-style self-contained Project Data Folder manager.
 * Every project lives in its own folder under `filesDir/projects/<projectId>/`:
 *   - `project.lcprj`  (non-destructive EditRecipe + transcript, written atomically)
 *   - `meta.json`      (Home showcase metadata: title, duration, edit count, timestamp)
 *   - `thumb.jpg`      (cached cover frame)
 *   - `media/`         (project-owned copies of transient/cache assets like subtitles, enhanced audio, proxies)
 */
object DraftManager {
    private const val TAG = "DraftManager"
    private const val PROJECTS_DIR = "projects"
    private const val LEGACY_DRAFTS_DIR = "drafts"
    private const val MEDIA_SUBDIR = "media"
    private const val PROJECT_FILE = "project.lcprj"
    private const val META_FILE = "meta.json"
    private const val THUMB_FILE = "thumb.jpg"

    private val gson = Gson()

    fun createNewDraftId(): String = "proj_${System.currentTimeMillis()}"

    fun getProjectsRoot(context: Context): File =
        File(context.filesDir, PROJECTS_DIR).apply { mkdirs() }

    fun getProjectFolder(context: Context, projectId: String): File {
        val primary = File(getProjectsRoot(context), projectId)
        if (primary.exists()) return primary
        val legacy = File(File(context.filesDir, LEGACY_DRAFTS_DIR), projectId)
        return if (legacy.exists()) legacy else primary
    }

    fun getDraftProjectFile(context: Context, projectId: String): File =
        File(getProjectFolder(context, projectId), PROJECT_FILE)

    /**
     * Atomically saves [project] and its project-local assets into `filesDir/projects/[draftId]/`.
     */
    @Synchronized
    fun saveDraft(
        context: Context,
        draftId: String,
        title: String,
        project: VideoProject,
        durationMs: Long,
        thumbnailSourcePath: String? = null
    ): DraftMeta? {
        return try {
            val projectDir = File(getProjectsRoot(context), draftId).apply { mkdirs() }
            val mediaDir = File(projectDir, MEDIA_SUBDIR).apply { mkdirs() }

            // Persist any cache-backed operation files into this project's own media/ folder
            val persistentProject = persistProjectAssets(context, project, mediaDir)

            val cleanTitle = title.trim().ifEmpty {
                persistentProject.sourceName.substringBeforeLast('.').ifBlank { "Untitled Project" }
            }
            val recipe = EditRecipe.fromVideoProject(cleanTitle, persistentProject)
            val json = ProjectSerializer.serialize(recipe)

            // Atomic write: .tmp -> rename so sudden kills never corrupt the project file
            val projectFile = File(projectDir, PROJECT_FILE)
            val projectTmp = File(projectDir, "$PROJECT_FILE.tmp")
            projectTmp.writeText(json)
            if (projectFile.exists()) projectFile.delete()
            if (!projectTmp.renameTo(projectFile)) {
                projectTmp.copyTo(projectFile, overwrite = true)
                projectTmp.delete()
            }

            // Generate cover thumbnail once
            val thumbFile = File(projectDir, THUMB_FILE)
            if (!thumbFile.exists()) {
                generateThumbnail(context, persistentProject.sourceUri, thumbnailSourcePath, thumbFile)
            }

            val meta = DraftMeta(
                draftId = draftId,
                title = cleanTitle,
                sourceUriString = persistentProject.sourceUri.toString(),
                lastModifiedAt = System.currentTimeMillis(),
                durationMs = durationMs.coerceAtLeast(0L),
                editCount = persistentProject.getOperationCount(),
                thumbnailPath = if (thumbFile.exists()) thumbFile.absolutePath else null
            )

            val metaFile = File(projectDir, META_FILE)
            val metaTmp = File(projectDir, "$META_FILE.tmp")
            metaTmp.writeText(gson.toJson(meta))
            if (metaFile.exists()) metaFile.delete()
            if (!metaTmp.renameTo(metaFile)) {
                metaTmp.copyTo(metaFile, overwrite = true)
                metaTmp.delete()
            }

            meta
        } catch (e: Exception) {
            Log.e(TAG, "Auto-save project failed for $draftId: ${e.message}", e)
            null
        }
    }

    @Synchronized
    fun listDrafts(context: Context): List<DraftMeta> {
        val dirs = mutableListOf<File>()
        getProjectsRoot(context).listFiles()?.filter { it.isDirectory }?.let { dirs.addAll(it) }
        val legacyRoot = File(context.filesDir, LEGACY_DRAFTS_DIR)
        if (legacyRoot.exists()) {
            legacyRoot.listFiles()?.filter { it.isDirectory }?.let { dirs.addAll(it) }
        }

        val seenIds = mutableSetOf<String>()
        val results = mutableListOf<DraftMeta>()
        for (dir in dirs) {
            val projFile = File(dir, PROJECT_FILE)
            val metaFile = File(dir, META_FILE)
            if (!projFile.exists() || !metaFile.exists()) continue
            try {
                val meta = gson.fromJson(metaFile.readText(), DraftMeta::class.java)
                if (meta != null && meta.draftId.isNotBlank() && seenIds.add(meta.draftId)) {
                    results.add(meta)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Skipping unreadable project ${dir.name}: ${e.message}")
            }
        }
        return results.sortedByDescending { it.lastModifiedAt }
    }

    fun renameDraft(context: Context, draftId: String, newTitle: String): Boolean {
        val clean = newTitle.trim()
        if (clean.isEmpty()) return false
        return try {
            val dir = getProjectFolder(context, draftId)
            val metaFile = File(dir, META_FILE)
            if (!metaFile.exists()) return false
            val meta = gson.fromJson(metaFile.readText(), DraftMeta::class.java) ?: return false
            val updated = meta.copy(title = clean, lastModifiedAt = System.currentTimeMillis())
            metaFile.writeText(gson.toJson(updated))
            true
        } catch (e: Exception) {
            Log.e(TAG, "Rename project failed: ${e.message}")
            false
        }
    }

    fun deleteDraft(context: Context, draftId: String): Boolean {
        return try {
            val dir = getProjectFolder(context, draftId)
            if (dir.exists()) dir.deleteRecursively() else false
        } catch (e: Exception) {
            Log.e(TAG, "Delete project failed: ${e.message}")
            false
        }
    }

    /**
     * Moves/copies transient cacheDir assets referenced by operations into the project's own
     * persistent `media/` folder so projects survive cache cleanups cleanly.
     */
    private fun persistProjectAssets(
        context: Context,
        project: VideoProject,
        mediaDir: File
    ): VideoProject {
        val cacheRoot = context.cacheDir.absolutePath

        fun ensurePersistentUri(uri: Uri): Uri {
            if (uri.scheme != "file") return uri
            val path = uri.path ?: return uri
            if (!path.startsWith(cacheRoot)) return uri
            val src = File(path)
            if (!src.exists()) return uri
            val dest = File(mediaDir, src.name)
            if (!dest.exists()) {
                try {
                    src.copyTo(dest, overwrite = false)
                } catch (_: Exception) {
                    return uri
                }
            }
            return Uri.fromFile(dest)
        }

        val updatedOps = project.operations.map { op ->
            when (op) {
                is EditOperation.AddSubtitles -> op.copy(subtitlesUri = ensurePersistentUri(op.subtitlesUri))
                is EditOperation.EnhancedAudio -> op.copy(enhancedAudioUri = ensurePersistentUri(op.enhancedAudioUri))
                is EditOperation.AddBackgroundAudio -> op.copy(audioUri = ensurePersistentUri(op.audioUri))
                is EditOperation.AddImageOverlay -> op.copy(imageUri = ensurePersistentUri(op.imageUri))
                else -> op
            }
        }
        return project.copy(operations = updatedOps)
    }

    private fun generateThumbnail(
        context: Context,
        sourceUri: Uri,
        localPath: String?,
        outFile: File
    ) {
        val retriever = MediaMetadataRetriever()
        try {
            if (!localPath.isNullOrBlank() && File(localPath).exists()) {
                retriever.setDataSource(localPath)
            } else if (sourceUri.scheme == "file" && !sourceUri.path.isNullOrBlank()) {
                retriever.setDataSource(sourceUri.path)
            } else {
                retriever.setDataSource(context, sourceUri)
            }
            val frame = retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: return
            val targetW = 320
            val targetH = ((frame.height.toFloat() / frame.width.coerceAtLeast(1)) * targetW).toInt().coerceIn(90, 320)
            val scaled = Bitmap.createScaledBitmap(frame, targetW, targetH, true)
            FileOutputStream(outFile).use { fos ->
                scaled.compress(Bitmap.CompressFormat.JPEG, 80, fos)
            }
            if (scaled != frame) scaled.recycle()
            frame.recycle()
        } catch (e: Exception) {
            Log.w(TAG, "Thumbnail generation skipped: ${e.message}")
        } finally {
            try { retriever.release() } catch (_: Exception) {}
        }
    }
}
