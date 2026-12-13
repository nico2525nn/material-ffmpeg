package dev.materialffmpeg.app

import android.app.Application

class MaterialFfmpegApp : Application() {
    /** Jobs outlive Activity recreation, so the app holds a single runner */
    val jobs by lazy { JobRunner(this) }
}
