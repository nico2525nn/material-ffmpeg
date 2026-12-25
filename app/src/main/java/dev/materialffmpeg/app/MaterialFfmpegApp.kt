package dev.materialffmpeg.app

import android.app.Application
import dev.materialffmpeg.engine.EngineClient
import dev.materialffmpeg.preset.CommandBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * Composition root. Everything here outlives Activity recreation (a job keeps running while the screen is rebuilt).
 * All engine users share one [EngineClient], which runs one tool at a time.
 */
class MaterialFfmpegApp : Application() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val engine by lazy { EngineClient.get(this) }

    val hwEncoders by lazy { HwEncoderCatalog(this) }
    val selfTest by lazy { HwSelfTest(this, engine, hwEncoders, scope) }
    val queries by lazy { EngineQueries(this, engine, selfTest) }
    val jobs by lazy { JobRunner(this, engine, CommandBuilder(hwEncoders, HwDecoderCatalog()), selfTest, scope) }

    fun prewarm() = engine.prewarm()
    fun releasePrewarm() = engine.releasePrewarm()
}
