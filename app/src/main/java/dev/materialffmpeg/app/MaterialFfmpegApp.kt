package dev.materialffmpeg.app

import android.app.Application
import dev.materialffmpeg.engine.EngineClient
import dev.materialffmpeg.preset.CommandBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * Composition root. Everything here outlives Activity recreation (a job keeps running while the screen is rebuilt).
 * Jobs and the self-test share one [EngineClient], which runs one tool at a time. What the UI asks goes to another one.
 */
class MaterialFfmpegApp : Application() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val engine by lazy { EngineClient.get(this) }
    private val queryEngine by lazy { EngineClient.forQueries(this) }

    private val hwDecoders = HwDecoderCatalog()
    val hwEncoders by lazy { HwEncoderCatalog(this, hwDecoders) }
    val selfTest by lazy { HwSelfTest(this, engine, hwEncoders, scope) }
    val queries by lazy { EngineQueries(this, queryEngine) }
    val jobs by lazy { JobQueue(this, engine, CommandBuilder(hwEncoders, hwDecoders), queries::probe, selfTest, scope) }

    fun prewarm() {
        queryEngine.prewarm()
        engine.prewarm()
    }

    fun releasePrewarm() {
        queryEngine.releasePrewarm()
        engine.releasePrewarm()
    }
}
