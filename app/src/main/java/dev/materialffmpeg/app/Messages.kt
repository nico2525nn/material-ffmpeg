package dev.materialffmpeg.app

import android.content.Context
import dev.materialffmpeg.engine.EngineStartException
import dev.materialffmpeg.preset.Note
import dev.materialffmpeg.preset.Problem

/** The text to show for an exception. Those of the engine module carry no localized one */
fun Context.messageOf(e: Exception): String = when (e) {
    is EngineStartException -> getString(R.string.error_engine_start)
    else -> e.message ?: e.toString()
}

fun Context.textOf(p: Problem): String = when (p) {
    Problem.NoStreams -> getString(R.string.problem_no_streams)
    is Problem.CannotCopy -> getString(R.string.problem_cannot_copy, p.container.label, p.codecs.joinToString())
    is Problem.NotAllowed -> getString(R.string.problem_not_allowed, p.container.label, p.codec)
    Problem.EndBeforeStart -> getString(R.string.problem_end_before_start)
    is Problem.NoTenBit -> getString(R.string.problem_no_ten_bit, p.encoder)
    is Problem.TenBitNeedsDirect -> getString(R.string.problem_ten_bit_direct, p.encoder)
    is Problem.NoHardwareEncoder -> getString(R.string.problem_no_hw_encoder, p.codec.label, p.width, p.height, p.mode.label)
}

fun Context.textOf(n: Note): String = when (n) {
    is Note.SubtitlesDropped -> getString(R.string.note_subtitles_dropped, n.container.label, n.codecs.joinToString())
    is Note.AudioDropped -> if (n.undecodable) getString(R.string.note_audio_undecodable, n.codecs.joinToString()) else getString(R.string.note_audio_single)
    Note.OtherVideoDropped -> getString(R.string.note_video_single)
    Note.StartAfterFile -> getString(R.string.note_start_after_file)
    Note.CoverDropped -> getString(R.string.note_cover_dropped)
}
