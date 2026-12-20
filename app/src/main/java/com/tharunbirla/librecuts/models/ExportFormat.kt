package com.tharunbirla.librecuts.models

enum class ExportFormat(
    val extension: String,
    val mimeType: String,
    val audioOnly: Boolean = false,
    val audioOptions: String = "-c:a aac"
) {
    MP4("mp4", "video/mp4"),
    MKV("mkv", "video/x-matroska"),
    MOV("mov", "video/quicktime"),
    MP3("mp3", "audio/mpeg", true, "-c:a libmp3lame -b:a 192k"),
    OGG("ogg", "audio/ogg", true, "-c:a libvorbis -q:a 5");

    companion object {
        fun forMode(audioOnly: Boolean) = entries.filter { it.audioOnly == audioOnly }

        fun defaultFor(audioOnly: Boolean) = if (audioOnly) MP3 else MP4

        fun fromId(id: String?, audioOnly: Boolean): ExportFormat =
            entries.firstOrNull { it.name == id } ?: defaultFor(audioOnly)
    }
}
