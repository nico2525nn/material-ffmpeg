package dev.materialffmpeg.app

import android.app.Application

class MaterialFfmpegApp : Application() {
    /** ジョブは画面 (Activity) の再生成をまたいで続くので、アプリに 1 つだけ持つ */
    val jobs by lazy { JobRunner(this) }
}
