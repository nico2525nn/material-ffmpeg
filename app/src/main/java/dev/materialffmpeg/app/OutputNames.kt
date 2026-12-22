package dev.materialffmpeg.app

import dev.materialffmpeg.command.CommandTemplate
import dev.materialffmpeg.preset.MediaKind
import dev.materialffmpeg.preset.OutputSettings
import dev.materialffmpeg.preset.VideoSettings

/**
 * File name of a builder-screen output: `<input name>_<what was done>.<ext>`, where the middle part is the
 * video codec, the custom encoder, "audio" for audio-only outputs or "remux" when nothing is re-encoded.
 */
fun outputFileName(inputName: String, settings: OutputSettings, ext: String, kind: MediaKind): String {
    val tag = when (val v = settings.video) {
        is VideoSettings.Encode -> v.encoder.codec.ffName
        is VideoSettings.Custom -> v.encoder
        else -> if (kind == MediaKind.AUDIO) "audio" else "remux"
    }
    return "${CommandTemplate.baseName(inputName)}_$tag.$ext"
}
