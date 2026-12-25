package dev.materialffmpeg.app

import android.net.Uri
import dev.materialffmpeg.preset.MediaInfo
import dev.materialffmpeg.preset.OutputSettings

data class InputFile(val uri: Uri, val name: String, val size: Long)

/** What the user asked for */
sealed interface JobRequest {
    val input: InputFile?

    /** The request without what was only looked up in advance: equal ones do the same */
    val key: JobRequest
}

/**
 * From the main screen. Without [info] the file is probed when its turn comes, and [settings] are adapted to it.
 * [forSong]: they were made for a file without video
 */
data class SettingsJob(
    override val input: InputFile, val info: MediaInfo?, val settings: OutputSettings, val extraArgs: List<String>, val forSong: Boolean = false,
) : JobRequest {
    override val key get() = copy(info = null)
}

/** From the command screen. [info] only serves the progress */
data class CommandJob(val command: String, override val input: InputFile?, val info: MediaInfo?) : JobRequest {
    override val key get() = copy(info = null)
}

data class JobEntry(val id: Long, val request: JobRequest, val state: JobState) {
    /** Waiting or running */
    val isPending get() = state == JobState.Waiting || state is JobState.Running
}

sealed interface JobState {
    data object Waiting : JobState

    data class Running(
        /** The encoder or the program; null while preparing or saving */
        val label: String? = null,
        /** Null until FFmpeg has named its codecs, and when no video is encoded */
        val pipeline: Pipeline? = null,
        /** 0..1, or null when unknown (indeterminate) */
        val fraction: Float? = null,
        val speed: Double = 0.0,
        val etaSec: Long? = null,
        val stalled: Boolean = false,
        /** The encode is done and the output is being copied to Downloads */
        val saving: Boolean = false,
    ) : JobState

    data class Done(
        val outputs: List<Uri>,
        val mime: String,
        val inputSize: Long,
        val outputSize: Long,
        val elapsedMs: Long,
        /** The outputs belong together in a folder (HLS, DASH) and are useless one by one */
        val isSet: Boolean = false,
        /** Null when no video was encoded */
        val pipeline: Pipeline? = null,
    ) : JobState

    data class Failed(
        val message: String,
        /** The HW encoder may be to blame, so the same job can be offered with a SW encoder */
        val softwareRetry: SettingsJob? = null,
        /** The log explains nothing: Android stopped the job, and the part done until then is saved */
        val partial: Boolean = false,
        /** The end of the log, unless [partial] */
        val log: List<String> = emptyList(),
    ) : JobState
}
