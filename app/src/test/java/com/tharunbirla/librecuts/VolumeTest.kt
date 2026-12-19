package com.tharunbirla.librecuts

import android.media.MediaMetadataRetriever
import android.net.Uri
import com.tharunbirla.librecuts.models.EditOperation
import com.tharunbirla.librecuts.models.EditRecipe
import com.tharunbirla.librecuts.models.clipVolume
import com.tharunbirla.librecuts.models.masterVolume
import com.tharunbirla.librecuts.utils.ProjectSerializer
import com.tharunbirla.librecuts.viewmodels.VideoEditingViewModel
import com.tharunbirla.librecuts.viewmodels.addBackgroundAudioOperation
import com.tharunbirla.librecuts.viewmodels.addMergeOperation
import com.tharunbirla.librecuts.viewmodels.addMuteAudioOperation
import com.tharunbirla.librecuts.viewmodels.deleteSequenceSegment
import com.tharunbirla.librecuts.viewmodels.setClipVolume
import com.tharunbirla.librecuts.viewmodels.setMasterVolume
import com.tharunbirla.librecuts.viewmodels.splitVideoSegment
import com.tharunbirla.librecuts.viewmodels.toggleMuteClip
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowMediaMetadataRetriever

/**
 * Clip volume and overall volume: how they are stored, how they follow a clip through
 * timeline edits, and where they land in the exported FFmpeg audio graph.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class VolumeTest {

    private val mainPath = "/videos/main.mp4"
    private val secondPath = "/videos/second.mp4"
    private val musicPath = "/audio/music.mp3"
    private val outputPath = "/videos/out.mp4"

    private fun registerVideo(path: String, hasAudio: Boolean = true) {
        ShadowMediaMetadataRetriever.addMetadata(path, MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO, if (hasAudio) "yes" else null)
        ShadowMediaMetadataRetriever.addMetadata(path, MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH, "1280")
        ShadowMediaMetadataRetriever.addMetadata(path, MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT, "720")
        ShadowMediaMetadataRetriever.addMetadata(path, MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION, "0")
        ShadowMediaMetadataRetriever.addMetadata(path, MediaMetadataRetriever.METADATA_KEY_DURATION, "10000")
    }

    private fun newViewModel(mainHasAudio: Boolean = true): VideoEditingViewModel {
        registerVideo(mainPath, mainHasAudio)
        registerVideo(secondPath)
        return VideoEditingViewModel().apply {
            initializeProject(Uri.parse("file://$mainPath"), "main.mp4")
        }
    }

    private fun VideoEditingViewModel.addSecondClip() {
        addMergeOperation(listOf(EditOperation.MergeItem(Uri.parse("file://$secondPath"), 10000L)))
    }

    private fun VideoEditingViewModel.exportCommand(): String {
        val command = buildConsolidatedFFmpegCommand(mainPath, outputPath)
        assertNotNull(command)
        return command!!
    }

    private fun VideoEditingViewModel.operations(): List<EditOperation> = project.value!!.operations

    // ── Model ───────────────────────────────────────────────────────────────

    @Test
    fun volume_defaultsToOriginalLevel() {
        val viewModel = newViewModel()
        viewModel.addSecondClip()

        assertEquals(1.0f, viewModel.operations().clipVolume(0))
        assertEquals(1.0f, viewModel.operations().clipVolume(1))
        assertEquals(1.0f, viewModel.operations().masterVolume())
    }

    @Test
    fun clipVolume_isStoredPerClip() {
        val viewModel = newViewModel()
        viewModel.addSecondClip()

        viewModel.setClipVolume(0, 0.5f)
        viewModel.setClipVolume(1, 1.5f)

        assertEquals(0.5f, viewModel.operations().clipVolume(0))
        assertEquals(1.5f, viewModel.operations().clipVolume(1))
    }

    @Test
    fun volume_backAtOriginalLevel_leavesNoOperationBehind() {
        val viewModel = newViewModel()

        viewModel.setClipVolume(0, 0.5f)
        viewModel.setMasterVolume(1.5f)
        viewModel.setClipVolume(0, 1.0f)
        viewModel.setMasterVolume(1.0f)

        assertTrue(viewModel.operations().isEmpty())
    }

    @Test
    fun volume_isUndoable() {
        val viewModel = newViewModel()

        viewModel.setClipVolume(0, 0.5f)
        viewModel.undo()

        assertEquals(1.0f, viewModel.operations().clipVolume(0))
    }

    @Test
    fun split_keepsVolumeOnBothHalves() {
        val viewModel = newViewModel()
        viewModel.addSecondClip()
        viewModel.setClipVolume(0, 0.5f)
        viewModel.setClipVolume(1, 1.5f)

        viewModel.splitVideoSegment(0, 4000L, Uri.parse("file://$mainPath"), 10000L)
        viewModel.splitVideoSegment(2, 6000L, Uri.parse("file://$secondPath"), 10000L)

        assertEquals(listOf(0.5f, 0.5f, 1.5f, 1.5f), (0..3).map { viewModel.operations().clipVolume(it) })
    }

    @Test
    fun deletingFirstClip_keepsVolumeOfThePromotedClip() {
        val viewModel = newViewModel()
        viewModel.addSecondClip()
        viewModel.setClipVolume(0, 0.5f)
        viewModel.setClipVolume(1, 1.5f)

        viewModel.deleteSequenceSegment(0)

        assertEquals(1.5f, viewModel.operations().clipVolume(0))
        assertEquals(1, viewModel.operations().count { it is EditOperation.VolumeMain })
    }

    // ── Project files ───────────────────────────────────────────────────────

    @Test
    fun projectFile_roundTripsVolume() {
        val viewModel = newViewModel()
        viewModel.addSecondClip()
        viewModel.setClipVolume(0, 0.5f)
        viewModel.setClipVolume(1, 1.5f)
        viewModel.setMasterVolume(0.8f)

        val json = ProjectSerializer.serialize(EditRecipe.fromVideoProject("project", viewModel.project.value!!))
        val restored = ProjectSerializer.deserialize(json).operations

        assertEquals(0.5f, restored.clipVolume(0))
        assertEquals(1.5f, restored.clipVolume(1))
        assertEquals(0.8f, restored.masterVolume())
    }

    @Test
    fun projectFile_savedBeforeClipVolume_loadsAtOriginalLevel() {
        val viewModel = newViewModel()
        viewModel.addSecondClip()
        val json = ProjectSerializer.serialize(EditRecipe.fromVideoProject("project", viewModel.project.value!!))
        val legacyJson = json.replace(",\"volume\":1.0", "")
        assertFalse(legacyJson.contains("volume"))

        val restored = ProjectSerializer.deserialize(legacyJson).operations

        assertEquals(1.0f, restored.clipVolume(1))
    }

    // ── Export: single clip ─────────────────────────────────────────────────

    @Test
    fun export_withoutVolume_hasNoVolumeFilter() {
        val viewModel = newViewModel()
        viewModel.addSecondClip()

        assertFalse(viewModel.exportCommand().contains("volume="))
    }

    @Test
    fun export_singleClip_appliesClipVolume() {
        val viewModel = newViewModel()
        viewModel.setClipVolume(0, 0.5f)

        val command = viewModel.exportCommand()

        assertTrue(command, command.contains("[0:a]volume=0.5[mainvol]"))
        assertTrue(command, command.contains("-map \"[mainvol]\""))
    }

    @Test
    fun export_singleClip_appliesOverallVolume() {
        val viewModel = newViewModel()
        viewModel.setMasterVolume(1.5f)

        val command = viewModel.exportCommand()

        assertTrue(command, command.contains("[0:a]volume=1.5[mastera]"))
        assertTrue(command, command.contains("-map \"[mastera]\""))
    }

    @Test
    fun export_singleClip_appliesOverallVolumeAfterClipVolume() {
        val viewModel = newViewModel()
        viewModel.setClipVolume(0, 0.5f)
        viewModel.setMasterVolume(1.5f)

        val command = viewModel.exportCommand()

        assertTrue(command, command.contains("[0:a]volume=0.5[mainvol];[mainvol]volume=1.5[mastera]"))
        assertTrue(command, command.contains("-map \"[mastera]\""))
    }

    @Test
    fun export_singleClipWithoutAudio_addsNoAudioFilter() {
        val viewModel = newViewModel(mainHasAudio = false)
        viewModel.setClipVolume(0, 0.5f)
        viewModel.setMasterVolume(1.5f)

        val command = viewModel.exportCommand()

        assertFalse(command, command.contains("volume="))
        assertFalse(command, command.contains("[0:a]"))
    }

    @Test
    fun export_withAudioTrack_scalesClipBeforeTheMixAndOverallVolumeAfterIt() {
        val viewModel = newViewModel()
        viewModel.addBackgroundAudioOperation(Uri.parse("file://$musicPath"))
        viewModel.setClipVolume(0, 0.5f)
        viewModel.setMasterVolume(1.5f)

        val command = viewModel.exportCommand()

        assertTrue(command, command.contains("[0:a]volume=0.5[mainvol]"))
        assertTrue(command, command.contains("[mainvol][1:a]amix=inputs=2:duration=longest[outa]"))
        assertTrue(command, command.contains("[outa]volume=1.5[mastera]"))
        assertTrue(command, command.contains("-map \"[mastera]\""))
    }

    @Test
    fun export_whenProjectIsMuted_ignoresVolume() {
        val viewModel = newViewModel()
        viewModel.setClipVolume(0, 0.5f)
        viewModel.setMasterVolume(1.5f)
        viewModel.addMuteAudioOperation()

        val command = viewModel.exportCommand()

        assertFalse(command, command.contains("volume="))
        assertTrue(command, command.contains(" -an"))
    }

    @Test
    fun export_whenAudioTrackReplacesOriginalAudio_ignoresClipVolume() {
        val viewModel = newViewModel()
        viewModel.addBackgroundAudioOperation(Uri.parse("file://$musicPath"), removeOriginalAudio = true)
        viewModel.setClipVolume(0, 0.5f)
        viewModel.setMasterVolume(1.5f)

        val command = viewModel.exportCommand()

        assertFalse(command, command.contains("[mainvol]"))
        assertFalse(command, command.contains("[0:a]"))
        assertTrue(command, command.contains("[outa]volume=1.5[mastera]"))
    }

    @Test
    fun export_audioOnly_appliesVolume() {
        val viewModel = newViewModel()
        viewModel.setExportSettings(1080, 30, true)
        viewModel.setClipVolume(0, 0.5f)
        viewModel.setMasterVolume(1.5f)

        val command = viewModel.exportCommand()

        assertTrue(command, command.contains("[0:a]volume=0.5[mainvol];[mainvol]volume=1.5[mastera]"))
        assertTrue(command, command.contains("-map \"[mastera]\" -c:a libmp3lame"))
    }

    // ── Export: several clips ───────────────────────────────────────────────

    @Test
    fun export_severalClips_appliesEachClipVolume() {
        val viewModel = newViewModel()
        viewModel.addSecondClip()
        viewModel.setClipVolume(0, 0.5f)
        viewModel.setClipVolume(1, 1.5f)

        val command = viewModel.exportCommand()

        assertTrue(command, command.contains("[0:a]asetpts=PTS-STARTPTS,aformat=sample_rates=44100:channel_layouts=stereo,volume=0.5[anorm0]"))
        assertTrue(command, command.contains("[1:a]asetpts=PTS-STARTPTS,aformat=sample_rates=44100:channel_layouts=stereo,volume=1.5[anorm1]"))
    }

    @Test
    fun export_severalClips_leavesUntouchedClipsAlone() {
        val viewModel = newViewModel()
        viewModel.addSecondClip()
        viewModel.setClipVolume(1, 1.5f)

        val command = viewModel.exportCommand()

        assertTrue(command, command.contains("[0:a]asetpts=PTS-STARTPTS,aformat=sample_rates=44100:channel_layouts=stereo[anorm0]"))
    }

    @Test
    fun export_severalClips_appliesOverallVolumeToTheFinalMix() {
        val viewModel = newViewModel()
        viewModel.addSecondClip()
        viewModel.setMasterVolume(1.5f)

        val command = viewModel.exportCommand()

        assertTrue(command, command.contains("[ccat0a]asetpts=PTS-STARTPTS[anorm0a]"))
        assertTrue(command, command.contains("[anorm0a]volume=1.5[mastera]"))
        assertTrue(command, command.contains("-map \"[mastera]\""))
    }

    @Test
    fun export_severalClipsWithAudioTrack_appliesOverallVolumeAfterTheMix() {
        val viewModel = newViewModel()
        viewModel.addSecondClip()
        viewModel.addBackgroundAudioOperation(Uri.parse("file://$musicPath"))
        viewModel.setMasterVolume(1.5f)

        val command = viewModel.exportCommand()

        assertTrue(command, command.contains("[outa]volume=1.5[mastera]"))
        assertTrue(command, command.contains("-map \"[mastera]\""))
    }

    @Test
    fun export_mutedClip_staysSilentWhateverItsVolume() {
        val viewModel = newViewModel()
        viewModel.addSecondClip()
        viewModel.setClipVolume(1, 1.5f)
        viewModel.toggleMuteClip(1)

        val command = viewModel.exportCommand()

        assertFalse(command, command.contains("volume="))
        assertTrue(command, command.contains("anullsrc=r=44100:cl=stereo,atrim=duration=10.0,asetpts=PTS-STARTPTS[anorm1]"))
    }

    @Test
    fun export_severalClips_clipWithoutAudio_getsNoVolumeFilter() {
        val viewModel = newViewModel(mainHasAudio = false)
        viewModel.addSecondClip()
        viewModel.setClipVolume(0, 0.5f)

        val command = viewModel.exportCommand()

        assertFalse(command, command.contains("volume="))
        assertFalse(command, command.contains("[0:a]"))
    }

    @Test
    fun export_severalClips_whenProjectIsMuted_ignoresOverallVolume() {
        val viewModel = newViewModel()
        viewModel.addSecondClip()
        viewModel.setMasterVolume(1.5f)
        viewModel.addMuteAudioOperation()

        val command = viewModel.exportCommand()

        assertFalse(command, command.contains("[mastera]"))
        assertTrue(command, command.contains(" -an"))
    }

    @Test
    fun export_severalClipsWithDuckedAudioTrack_scalesClipsBeforeDuckingAndOverallVolumeLast() {
        val viewModel = newViewModel()
        viewModel.addSecondClip()
        viewModel.addBackgroundAudioOperation(Uri.parse("file://$musicPath"), ducking = true)
        viewModel.setClipVolume(1, 0.5f)
        viewModel.setMasterVolume(1.5f)

        val command = viewModel.exportCommand()

        assertTrue(command, command.contains("stereo,volume=0.5[anorm1]"))
        assertTrue(command, command.contains("[anorm0a]asplit=2[main_split_0][main_split_1]"))
        assertTrue(command, command.contains("[main_split_0][ducked_0]amix=inputs=2:duration=longest[outa]"))
        assertTrue(command, command.contains("[outa]volume=1.5[mastera]"))
        assertTrue(command, command.contains("-map \"[mastera]\""))
    }

    @Test
    fun export_severalClips_audioOnly_appliesOverallVolume() {
        val viewModel = newViewModel()
        viewModel.addSecondClip()
        viewModel.setExportSettings(1080, 30, true)
        viewModel.setMasterVolume(1.5f)

        val command = viewModel.exportCommand()

        assertTrue(command, command.contains("[anorm0a]volume=1.5[mastera]"))
        assertTrue(command, command.contains("-map \"[mastera]\" -c:a libmp3lame"))
    }
}
