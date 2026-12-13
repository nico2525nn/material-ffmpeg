package dev.materialffmpeg.app

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.materialffmpeg.command.CommandLine
import dev.materialffmpeg.preset.AudioSettings
import dev.materialffmpeg.preset.CommandBuilder
import dev.materialffmpeg.preset.EncoderEntry
import dev.materialffmpeg.preset.EncoderHelp
import dev.materialffmpeg.preset.HwEncoder
import dev.materialffmpeg.preset.MediaInfo
import dev.materialffmpeg.preset.OutputSettings
import dev.materialffmpeg.preset.VideoCodec
import dev.materialffmpeg.preset.VideoEncoder
import dev.materialffmpeg.preset.VideoSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class MainViewModel(app: Application) : AndroidViewModel(app) {

    data class Input(val file: InputFile, val info: MediaInfo? = null, val error: String? = null) {
        val probing get() = info == null && error == null
    }

    /** 生成されるコマンド ({in} / {out.拡張子} 付き) と、実行できない理由 */
    data class Preview(val command: String, val problems: List<String>)

    private val jobs = (app as MaterialFfmpegApp).jobs
    val job = jobs.state
    val log = jobs.log

    private val _input = MutableStateFlow<Input?>(null)
    val input: StateFlow<Input?> = _input.asStateFlow()

    private val _settings = MutableStateFlow<OutputSettings?>(null)
    val settings: StateFlow<OutputSettings?> = _settings.asStateFlow()

    val command = MutableStateFlow("ffmpeg -i {in} -c:v libx264 -preset veryfast -crf 23 -c:a aac {out.mp4}")

    /** HW 自己診断の結果が変わったらコマンドも作り直す */
    val hwTesting = jobs.hwTesting
    val hwResults = jobs.hwEncoders.results

    val preview: StateFlow<Preview?> = combine(_input, _settings, jobs.hwEncoders.results) { input, settings, _ ->
        val info = input?.info ?: return@combine null
        settings ?: return@combine null
        val extra = runCatching { CommandLine.tokenize(settings.extraArgs) }
        val r = jobs.builder.build(settings, info, "{in}", "{out.${settings.container.ext}}", extra.getOrDefault(emptyList()))
        val problems = r.problems + listOfNotNull(extra.exceptionOrNull()?.let { "追加オプション: ${it.message}" })
        Preview("ffmpeg " + CommandLine.join(r.args), problems)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** この端末で使える HW エンコーダ (入力の解像度で判定) */
    fun hardwareAvailable(codec: VideoCodec): Boolean {
        val v = _input.value?.info?.video ?: return false
        return hwFor(codec) != null
    }

    /** 入力の解像度で使える HW エンコーダ (自己診断で失敗したレート制御・10bit は除かれている) */
    fun hwFor(codec: VideoCodec): HwEncoder? {
        val v = _input.value?.info?.video ?: return null
        return jobs.hwEncoders.find(codec, v.displayWidth, v.displayHeight, v.fps, null, false)
    }

    // --- 全エンコーダ (ffmpeg -encoders) と各エンコーダの AVOption ----------------------

    private val _encoders = MutableStateFlow<List<EncoderEntry>>(emptyList())
    val encoders: StateFlow<List<EncoderEntry>> = _encoders.asStateFlow()

    private val _helps = MutableStateFlow<Map<String, EncoderHelp>>(emptyMap())
    val helps: StateFlow<Map<String, EncoderHelp>> = _helps.asStateFlow()
    private val requested = mutableSetOf<String>()

    fun loadEncoders() {
        if (_encoders.value.isNotEmpty() || !requested.add("-encoders")) return
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { jobs.encoders() }.onSuccess { _encoders.value = it }.onFailure { requested.remove("-encoders") }
        }
    }

    fun loadHelp(encoder: String) {
        if (!requested.add(encoder)) return
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { jobs.encoderHelp(encoder) }
                .onSuccess { h -> _helps.update { it + (encoder to h) } }
                .onFailure { requested.remove(encoder) }
        }
    }

    /** 任意の映像エンコーダに切り替える (解像度と fps は引き継ぐ) */
    fun setCustomVideo(encoder: String) = update { s ->
        val (h, f) = when (val v = s.video) {
            is VideoSettings.Encode -> v.height to v.fps
            is VideoSettings.Custom -> v.height to v.fps
            else -> null to null
        }
        s.copy(video = VideoSettings.Custom(encoder, height = h, fps = f))
    }

    fun updateCustomVideo(transform: (VideoSettings.Custom) -> VideoSettings.Custom) = update { s ->
        (s.video as? VideoSettings.Custom)?.let { s.copy(video = transform(it)) } ?: s
    }

    fun setVideoOptions(options: Map<String, String>) = update { s ->
        when (val v = s.video) {
            is VideoSettings.Encode -> s.copy(video = v.copy(options = options))
            is VideoSettings.Custom -> s.copy(video = v.copy(options = options))
            else -> s
        }
    }

    fun setAudioOptions(options: Map<String, String>) = update { s ->
        when (val a = s.audio) {
            is AudioSettings.Encode -> s.copy(audio = a.copy(options = options))
            is AudioSettings.Custom -> s.copy(audio = a.copy(options = options))
            else -> s
        }
    }

    fun open(uri: Uri) {
        if (jobs.busy) return
        jobs.dismiss()
        viewModelScope.launch(Dispatchers.IO) {
            val file = runCatching { jobs.describe(uri) }.getOrElse { InputFile(uri, uri.lastPathSegment ?: "input", 0) }
            _input.value = Input(file)
            _settings.value = null
            runCatching { jobs.probe(uri) }
                .onSuccess { info ->
                    _input.value = Input(file, info = info)
                    _settings.value = CommandBuilder.defaults(info)
                }
                .onFailure { _input.value = Input(file, error = it.message ?: "読み込めませんでした") }
        }
    }

    fun clear() {
        if (jobs.busy) return
        jobs.dismiss()
        _input.value = null
        _settings.value = null
    }

    fun update(transform: (OutputSettings) -> OutputSettings) = _settings.update { it?.let(transform) }

    /** 映像のコーデックを選ぶ。null = コピー。HW エンコーダがあれば HW を初期値にする */
    fun setVideoCodec(codec: VideoCodec?) {
        val v = _input.value?.info?.video ?: return
        update { s ->
            if (codec == null) return@update s.copy(video = VideoSettings.Copy)
            val current = s.video as? VideoSettings.Encode
            if (current?.encoder?.codec == codec) return@update s
            val encoder = VideoEncoder.forCodec(codec).let { list ->
                list.firstOrNull { it.hardware && hardwareAvailable(codec) } ?: list.first { !it.hardware }
            }
            s.copy(video = CommandBuilder.defaultEncode(encoder, v, current?.height).copy(fps = current?.fps))
        }
    }

    fun setVideoEncoder(encoder: VideoEncoder) {
        val v = _input.value?.info?.video ?: return
        update { s ->
            val current = s.video as? VideoSettings.Encode
            s.copy(video = CommandBuilder.defaultEncode(encoder, v, current?.height).copy(fps = current?.fps))
        }
    }

    fun updateVideo(transform: (VideoSettings.Encode) -> VideoSettings.Encode) = update { s ->
        (s.video as? VideoSettings.Encode)?.let { s.copy(video = transform(it)) } ?: s
    }

    fun setAudio(audio: AudioSettings) = update { it.copy(audio = audio) }

    fun run() {
        val input = _input.value ?: return
        val info = input.info ?: return
        val s = _settings.value ?: return
        jobs.runSettings(input.file, info, s, runCatching { CommandLine.tokenize(s.extraArgs) }.getOrDefault(emptyList()))
    }

    /** HW エンコーダで失敗した時: 同じコーデックの SW エンコーダに切り替えて再実行 */
    fun retryWithSoftware() {
        val e = _settings.value?.video as? VideoSettings.Encode ?: return
        VideoEncoder.forCodec(e.encoder.codec).firstOrNull { !it.hardware }?.let { setVideoEncoder(it) }
        jobs.dismiss()
        run()
    }

    /** 生成したコマンドをコマンド画面で編集する */
    fun editInCommand() {
        preview.value?.let { command.value = it.command }
    }

    fun runCommand() {
        val input = _input.value
        jobs.runCommand(command.value, input?.file, input?.info)
    }

    fun cancel() = jobs.cancel()
    fun dismiss() = jobs.dismiss()
}
