package dev.materialffmpeg.app

import android.app.Application
import android.net.Uri
import android.util.Log
import android.widget.Toast
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import dev.materialffmpeg.command.CommandLine
import dev.materialffmpeg.command.CommandTemplate
import dev.materialffmpeg.preset.AudioSettings
import dev.materialffmpeg.preset.CommandBuilder
import dev.materialffmpeg.preset.EncoderEntry
import dev.materialffmpeg.preset.EncoderHelp
import dev.materialffmpeg.preset.HwEncoder
import dev.materialffmpeg.preset.MediaInfo
import dev.materialffmpeg.preset.Note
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
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import java.util.concurrent.ConcurrentHashMap

class MainViewModel(app: Application, private val saved: SavedStateHandle) : AndroidViewModel(app) {

    data class Input(val file: InputFile, val info: MediaInfo? = null, val error: String? = null) {
        val probing get() = info == null && error == null
    }

    /** The generated command (with {in} / {out.ext}) and the reasons it cannot run */
    data class Preview(
        val command: String, val problems: List<Problem>, val notes: List<Note>, val extraOptionsError: CommandLine.ParseException?,
    ) {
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

    val command = saved.getMutableStateFlow("command", "ffmpeg -i {in} -c:v libx264 -preset veryfast -crf 23 -c:a aac {out.mp4}")

    /** Text fields whose text is not valid. Nothing runs meanwhile: the settings still hold the last valid value */
    private val _invalidFields = MutableStateFlow<Set<Any>>(emptySet())
    val invalidFields: StateFlow<Set<Any>> = _invalidFields.asStateFlow()

    fun setFieldValid(field: Any, valid: Boolean) = _invalidFields.update { if (valid) it - field else it + field }

    /** Rebuild the command when the HW self-test results change */
    val hwTesting = mff.selfTest.running
    val hwResults = hwEncoders.results

    val preview: StateFlow<Preview?> = combine(_input, _settings, hwEncoders.results) { input, settings, _ ->
        val info = input?.info ?: return@combine null
        settings ?: return@combine null
        val (extra, extraError) = tokenizeExtra(settings.extraArgs)
        val r = jobs.builder.build(settings, info, "{in}", "{out.${settings.container.ext}}", extra)
        Preview("ffmpeg " + CommandLine.join(r.args), r.problems, r.notes, extraError)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /**
     * HW encoder usable at the output size, which [height] can make smaller than an input that is too large for it.
     * Rate controls that failed the self-test are excluded
     */
    fun hwFor(codec: VideoCodec, height: Int?): HwEncoder? {
        val v = _input.value?.info?.video ?: return null
        val (w, h) = CommandBuilder.outputSize(v, height)
        return hwEncoders.find(codec, w, h, null)
    }

    // --- All encoders (ffmpeg -encoders) and the AVOptions of each ----------------------

    private val _encoders = MutableStateFlow<List<EncoderEntry>>(emptyList())
    val encoders: StateFlow<List<EncoderEntry>> = _encoders.asStateFlow()

    private val _helps = MutableStateFlow<Map<String, EncoderHelp>>(emptyMap())
    val helps: StateFlow<Map<String, EncoderHelp>> = _helps.asStateFlow()
    private val requested: MutableSet<String> = ConcurrentHashMap.newKeySet()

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
                _loadErrors.update { it + (key to mff.messageOf(e)) }
            }
        }
    }

    /** Switches to any video encoder (keeps resolution and fps) */
    fun setCustomVideo(encoder: EncoderEntry) = update { s ->
        val (h, f) = when (val v = s.video) {
            is VideoSettings.Encode -> v.height to v.fps
            is VideoSettings.Custom -> v.height to v.fps
            else -> null to null
        }
        s.copy(video = VideoSettings.Custom(encoder.name, encoder.experimental, height = h, fps = f))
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
        read(uri, restored = null)
    }

    /** [restored]: the settings to go on with instead of the defaults, after Android recreated the process */
    private fun read(uri: Uri, restored: OutputSettings?) {
        saved[KEY_URI] = uri
        saved[KEY_SETTINGS] = restored?.let { Json.encodeToString(OutputSettings.serializer(), it) }
        val previous = opening
        opening = viewModelScope.launch(Dispatchers.IO) {
            previous?.cancelAndJoin() // or its result would replace this one
            jobs.state.first { it !is JobState.Running } // a job can outlive the screen; the engine is busy until then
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
                _settings.value = restored ?: CommandBuilder.defaults(info)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "probe $uri failed", e)
                _input.value = Input(file, error = mff.messageOf(e))
            }
        }
    }

    fun clear() {
        if (jobs.busy) return
        jobs.dismiss()
        val previous = opening
        opening = viewModelScope.launch {
            previous?.cancelAndJoin() // or the input would come back once it is read
            saved[KEY_URI] = null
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
            if ((s.video as? VideoSettings.Encode)?.encoder?.codec == codec) return@update s
            val height = when (val current = s.video) {
                is VideoSettings.Encode -> current.height
                is VideoSettings.Custom -> current.height
                else -> null
            }
            val encoder = VideoEncoder.forCodec(codec).let { list ->
                list.firstOrNull { it.hardware && hwFor(codec, height) != null } ?: list.first { !it.hardware }
            }
            s.copy(video = CommandBuilder.switchEncoder(s.video, encoder, v))
        }
    }

    fun setVideoEncoder(encoder: VideoEncoder) {
        val v = _input.value?.info?.video ?: return
        update { s -> s.copy(video = CommandBuilder.switchEncoder(s.video, encoder, v)) }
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
        if (_invalidFields.value.isNotEmpty()) return
        jobs.runSettings(SettingsJob(input.file, info, s, extra))
    }

    /** Runs the failed job again, as it was apart from the encoder, whatever was changed on the screen since */
    fun retryWithSoftware(job: SettingsJob) {
        jobs.dismiss()
        if (_input.value?.file?.uri == job.input.uri) _settings.value = job.settings
        jobs.runSettings(job)
    }

    /** Edits the generated command in the command screen */
    fun editInCommand() {
        preview.value?.let { command.value = it.command }
    }

    /** What the command consists of, with the placeholders as they are */
    fun commandArguments(): List<String> = try {
        CommandTemplate(command.value).arguments(null) { "" }
    } catch (_: CommandLine.ParseException) {
        emptyList() // running it reports the error
    }

    fun runCommand() {
        viewModelScope.launch {
            // Right after Android recreated the process (behind the permission dialog), the input may not be back yet
            if (_input.value == null) opening?.join()
            val input = _input.value
            jobs.runCommand(command.value, input?.file, input?.info)
        }
    }

    fun cancel() = jobs.cancel()
    fun dismiss() = jobs.dismiss()

    private fun tokenizeExtra(text: String): Pair<List<String>, CommandLine.ParseException?> = try {
        CommandLine.tokenize(text) to null
    } catch (e: CommandLine.ParseException) {
        emptyList<String>() to e
    }

    init {
        val uri = saved.get<Uri>(KEY_URI)
        val settings = saved.get<String>(KEY_SETTINGS)
        if (uri != null) read(uri, settings?.let { Json.decodeFromString(OutputSettings.serializer(), it) })
        viewModelScope.launch {
            _settings.drop(1).collect { s -> saved[KEY_SETTINGS] = s?.let { Json.encodeToString(OutputSettings.serializer(), it) } }
        }
    }

    companion object {
        private const val TAG = "MffMain"
        const val ENCODERS_KEY = "-encoders"
        private const val KEY_URI = "uri"
        private const val KEY_SETTINGS = "settings"
    }
}
