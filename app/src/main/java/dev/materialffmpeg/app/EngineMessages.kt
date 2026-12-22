package dev.materialffmpeg.app

import android.content.Context
import dev.materialffmpeg.engine.EngineStartException

/** The text to show for an exception. Those of the engine module carry no localized one */
fun Context.messageOf(e: Exception): String = when (e) {
    is EngineStartException -> getString(R.string.error_engine_start)
    else -> e.message ?: e.toString()
}
