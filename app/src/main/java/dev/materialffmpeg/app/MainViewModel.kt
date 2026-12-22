package dev.materialffmpeg.app

import android.app.Application
import android.net.Uri
import android.util.Log
import android.widget.Toast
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
import dev.materialffmpeg.preset.Problem
import dev.materialffmpeg.preset.VideoCodec
import dev.materialffmpeg.preset.VideoEncoder
import dev.materialffmpeg.preset.VideoSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.ensureActive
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

    /** The generated command (with {in} / {out.ext}) and the reasons it cannot run */
    data class Preview(val command: String, val problems: List<Problem>, val extraOptionsError: CommandLine.ParseException?) {
        val runnable get() = problems.isEmpty() && extraOptionsError == null
    }

    private val mff = app as MaterialFfmpegApp
    private val jobs = mff.jobs
    private val queries = mff.queries
    private val hwEncoders = mff.hwEncoders
    val job = jobs.state
    val log = jobs.log

    private val _input = MutableStateFlow<Input?>(null)
    val input: StateFlow<Input?> = _input.asStateFlow()

    private val _settings = MutableStateFlow<OutputSettings?>(null)
    val settings: StateFlow<OutputSettings?> = _settings.asStateFlow()

    val command = MutableStateFlow("ffmpeg -i {in} -c:v libx264 -preset veryfast -crf 23 -c:a aac {out.mp4}")

    /** Rebuild the command when the HW self-test results change */
    val hwTesting = mff.selfTest.running
    val hwResults = hwEncoders.results

    val preview: StateFlow<Preview?> = combine(_input, _settings, hwEncoders.results) { input, settings, _ ->
        val info = input?.info ?: return@combine null
        settings ?: return@combine null
        val (extra, extraError) = tokenizeExtra(settings.extraArgs)
        val r = jobs.builder.build(settings, info, "{in}", "{out.${settings.container.ext}}", extra)
        Preview("ffmpeg " + CommandLine.join(r.args), r.problems, extraError)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** Whether this device has a usable HW encoder (judged at the input resolution) */
    fun hardwareAvailable(codec: VideoCodec): Boolean {
        val v = _input.value?.info?.video ?: return false
        return hwFor(codec) != null
    }

    /** HW encoder usable at the input resolution (rate controls / 10-bit that failed the self-test are excluded) */
    fun hwFor(codec: VideoCodec): HwEncoder? {
        val v = _input.value?.info?.video ?: return null
        return hwEncoders.find(codec, v.displayWidth, v.displayHeight, v.fps, null, false)
    }

    // --- All encoders (ffmpeg -encoders) and the AVOptions of each ----------------------

    private val _encoders = MutableStateFlow<List<EncoderEntry>>(emptyList())
    val encoders: StateFlow<List<EncoderEntry>> = _encoders.asStateFlow()

    private val _helps = MutableStateFlow<Map<String, EncoderHelp>>(emptyMap())
    val helps: StateFlow<Map<String, EncoderHelp>> = _helps.asStateFlow()
    private val requested = mutableSetOf<String>()

    /** Why loading `-encoders` (key ENCODERS_KEY) or `-h encoder=X` (key X) failed; shown instead of a spinner */
    private val _loadErrors = MutableStateFlow<Map<String, String>>(emptyMap())
    val loadErrors: StateFlow<Map<String, String>> = _loadErrors.asStateFlow()

    fun loadEncoders() = load(ENCODERS_KEY) { _encoders.value = queries.encoders() }

    fun loadHelp(encoder: String) = load(encoder) { queries.encoderHelp(encoder).let { h -> _helps.update { it + (encoder to h) } } }

    /** Runs [block] once per key. A failure is logged and published in [loadErrors]; asking again retries */
    private fun load(key: String, block: suspend () -> Unit) {
        if (!requested.add(key)) return
        _loadErrors.update { it - key }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "loading $key failed", e)
                requested.remove(key)
                _loadErrors.update { it + (key to (e.message ?: e.toString())) }
            }
        }
    }

    /** Switches to any video encoder (keeps resolution and fps) */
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

    private var opening: Job? = null

    fun open(uri: Uri) {
        if (jobs.busy) {
            Toast.makeText(mff, R.string.busy, Toast.LENGTH_SHORT).show()
            return
        }
        jobs.dismiss()
        val previous = opening
        opening = viewModelScope.launch(Dispatchers.IO) {
            previous?.cancelAndJoin() // or its result would replace this one
            val file = try {
                jobs.describe(uri)
            } catch (e: Exception) {
                // Name and size are cosmetic (some providers refuse the query); probing below decides if it is usable
                Log.w(TAG, "describe $uri failed", e)
                InputFile(uri, uri.lastPathSegment ?: "input", 0)
            }
            ensureActive()
            _input.value = Input(file)
            _settings.value = null
            try {
                val info = queries.probe(uri)
                ensureActive()
                _input.value = Input(file, info = info)
                _settings.value = CommandBuilder.defaults(info)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "probe $uri failed", e)
                _input.value = Input(file, error = e.message.orEmpty()) // blank = generic message in the UI
            }
        }
    }

    fun clear() {
        if (jobs.busy) return
        jobs.dismiss()
        val previous = opening
        opening = viewModelScope.launch {
            previous?.cancelAndJoin() // or the input would come back once it is read
            _input.value = null
            _settings.value = null
        }
    }

    fun update(transform: (OutputSettings) -> OutputSettings) = _settings.update { it?.let(transform) }

    /** Picks the video codec. null = copy. Defaults to the HW encoder when there is one */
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
        // Never run with the extra options silently dropped; the preview shows the parse error and disables Run
        val (extra, error) = tokenizeExtra(s.extraArgs)
        if (error != null) return
        jobs.runSettings(input.file, info, s, extra)
    }

    /** After a HW encoder failure: switch to the SW encoder of the same codec and run again */
    fun retryWithSoftware() {
        val e = _settings.value?.video as? VideoSettings.Encode ?: return
        VideoEncoder.forCodec(e.encoder.codec).firstOrNull { !it.hardware }?.let { setVideoEncoder(it) }
        jobs.dismiss()
        run()
    }

    /** Edits the generated command in the command screen */
    fun editInCommand() {
        preview.value?.let { command.value = it.command }
    }

    fun runCommand() {
        val input = _input.value
        jobs.runCommand(command.value, input?.file, input?.info)
    }

    fun cancel() = jobs.cancel()
    fun dismiss() = jobs.dismiss()

    private fun tokenizeExtra(text: String): Pair<List<String>, CommandLine.ParseException?> = try {
        CommandLine.tokenize(text) to null
    } catch (e: CommandLine.ParseException) {
        emptyList<String>() to e
    }

    companion object {
        private const val TAG = "MffMain"
        const val ENCODERS_KEY = "-encoders"
    }
}
