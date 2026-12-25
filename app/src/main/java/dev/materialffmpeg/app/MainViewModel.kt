package dev.materialffmpeg.app

import android.app.Application
import android.content.Context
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
import java.util.concurrent.ConcurrentHashMap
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
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

class MainViewModel(app: Application, private val saved: SavedStateHandle) : AndroidViewModel(app) {

    /** [more]: files chosen together with [file], which get the same settings */
    data class Input(val file: InputFile, val more: List<InputFile> = emptyList(), val info: MediaInfo? = null, val error: String? = null) {
        val files get() = listOf(file) + more
        val probing get() = info == null && error == null
    }

    /** The generated command (with {in} / {out.ext}) and the reasons it cannot run */
    data class Preview(
        val command: String, val problems: List<Problem>, val notes: List<Note>, val extraOptionsError: CommandLine.ParseException?,
        /** Null when no video is encoded */
        val pipeline: Pipeline?,
    ) {
        val runnable get() = problems.isEmpty() && extraOptionsError == null
    }

    private val mff = app as MaterialFfmpegApp
    private val queue = mff.jobs
    private val store = MediaStoreOutput(app)
    private val queries = mff.queries
    private val hwEncoders = mff.hwEncoders
    val jobs = queue.jobs
    val log = queue.log

    private val _input = MutableStateFlow<Input?>(null)
    val input: StateFlow<Input?> = _input.asStateFlow()

    /** What the next file starts with. Set before one is chosen, and by the changes made with one open */
    private val prefs = app.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val kept = MutableStateFlow(prefs.getString(KEY_SETTINGS, null)?.let(::decode) ?: queue.builder.initial())

    /** For the open file; null until it has been read */
    private val _settings = MutableStateFlow<OutputSettings?>(null)

    /** The settings the open file was given, before and after they were adapted to it */
    private class Start(val chosen: OutputSettings, val adapted: OutputSettings)

    @Volatile
    private var start: Start? = null

    private fun start(info: MediaInfo) = kept.value.let { k -> Start(k, queue.builder.adapt(k, info)) }.also { start = it }

    val settings: StateFlow<OutputSettings> = combine(_settings, kept, hwEncoders.results) { s, kept, _ -> s ?: queue.builder.usable(kept) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, queue.builder.usable(kept.value))

    val command = saved.getMutableStateFlow("command", "ffmpeg -i {in} -c:v libx264 -preset veryfast -crf 23 -c:a aac {out.mp4}")

    /** Text fields whose text is not valid. Nothing runs meanwhile: the settings still hold the last valid value */
    private val _invalidFields = MutableStateFlow<Set<Any>>(emptySet())
    val invalidFields: StateFlow<Set<Any>> = _invalidFields.asStateFlow()

    fun setFieldValid(field: Any, valid: Boolean) = _invalidFields.update { if (valid) it - field else it + field }

    /** Rebuild the command when the HW self-test results change */
    val hwTesting = mff.selfTest.running
    val hwResults = hwEncoders.results

    fun hwSupport(): HwSupport {
        val b = queue.builder
        val encoders = VideoCodec.entries.associateWith(b::hardwareEncoder)
        return HwSupport(
            encoders.map { (codec, e) -> HwSupport.Codec(codec.label, b.hasDecoder(codec), codec == VideoCodec.HEVC && b.hasDecoder(codec, tenBit = true), e != null, e?.directTenBit == true) },
            scales = encoders.values.any { it?.gpu != null }, toneMaps = encoders.values.any { it?.gpuHdr == true },
        )
    }

    /** Without a file, only for the problems that do not depend on it */
    val preview: StateFlow<Preview?> = combine(_input, _settings, kept, hwEncoders.results) { input, opened, kept, _ ->
        val known = input?.info?.takeIf { opened != null }
        val info = known ?: CommandBuilder.ANY_INPUT
        val settings = opened ?: queue.builder.usable(kept)
        val (extra, extraError) = tokenizeExtra(settings.extraArgs)
        val r = queue.builder.build(settings, info, "{in}", "{out.${settings.container.ext}}", extra)
        if (known == null) Preview("", r.problems.filter { it is Problem.NotAllowed || it is Problem.NoTenBit }, emptyList(), extraError, null)
        else Preview("ffmpeg " + CommandLine.join(r.args), r.problems, r.notes, extraError, info.video?.takeIf { !settings.container.audioOnly }?.let { Pipeline.planned(r.decoding, settings.video, it) })
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** Changes only when jobs come and go, not with their progress */
    private val pending = queue.jobs.map(::pendingKeys).distinctUntilChanged()

    private fun pendingKeys(jobs: List<JobEntry>) = jobs.filter(JobEntry::isPending).mapTo(mutableSetOf()) { it.request.key }

    /** How many jobs [run] adds. Those that are waiting or running already do not count: adding them again would only be a second tap */
    val newJobs: StateFlow<Int> = combine(_input, _settings, pending) { _, _, _ -> notPending(settingsJobs()).size }
        .flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.Eagerly, 0)

    private fun notPending(requests: List<JobRequest>): List<JobRequest> {
        val pending = pendingKeys(queue.jobs.value)
        return requests.filter { it.key !in pending }
    }

    /**
     * HW encoder usable at the output size, which [height] can make smaller than an input that is too large for it.
     * Rate controls that failed the self-test are excluded
     */
    fun hwFor(codec: VideoCodec, height: Int?): HwEncoder? {
        val v = _input.value?.info?.video ?: return queue.builder.hardwareEncoder(codec)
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
        s.copy(video = VideoSettings.Custom(encoder.name, encoder.experimental, height = s.video.height, fps = s.video.fps))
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

    fun open(uris: List<Uri>) {
        if (uris.size > MAX_FILES) Toast.makeText(mff, mff.getString(R.string.too_many_files, MAX_FILES), Toast.LENGTH_LONG).show()
        if (uris.isNotEmpty()) read(uris.take(MAX_FILES), restored = null)
    }

    /** [restored]: the settings to go on with instead of the defaults, after Android recreated the process */
    private fun read(uris: List<Uri>, restored: OutputSettings?) {
        saved[KEY_URIS] = ArrayList(uris)
        saved[KEY_SETTINGS] = restored?.let(::encode)
        val previous = opening
        opening = viewModelScope.launch(Dispatchers.IO) {
            previous?.cancelAndJoin() // or its result would replace this one
            // Audio last: settings made for a video also work for audio, but not the other way round
            val files = uris.map { it to typeRank(it) }.sortedBy { it.second }.map { describe(it.first) }
            show(Input(files[0], files.drop(1)), null)
            // The settings are made for the first file that can be read. The others are jobs of their own, which say why they fail
            var error: String? = null
            for (file in files) {
                try {
                    val info = queries.probe(file.uri)
                    show(Input(file, files - file, info)) { start(info).let { restored ?: it.adapted } }
                    return@launch
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "probe ${file.uri} failed", e)
                    if (error == null) error = mff.messageOf(e)
                }
            }
            show(Input(files[0], files.drop(1), error = error), null)
        }
    }

    /** On the main thread like every change of the settings, so that none is made between the two or to the settings of another file */
    private suspend fun show(input: Input, settings: (() -> OutputSettings)?) = withContext(Dispatchers.Main.immediate) {
        ensureActive()
        _input.value = input
        _settings.value = settings?.invoke()
        // They may be about this file alone, such as a title
        if (settings != null) kept.update { it.copy(extraArgs = "") }
    }

    private fun typeRank(uri: Uri) = try {
        val type = mff.contentResolver.getType(uri).orEmpty()
        if (type.startsWith("video/")) 0 else if (type.startsWith("audio/")) 2 else 1
    } catch (e: SecurityException) {
        Log.w(TAG, "no type for $uri", e)
        1
    }

    private fun describe(uri: Uri): InputFile = try {
        store.describe(uri).let { (name, size) -> InputFile(uri, name, size) }
    } catch (e: Exception) {
        // Name and size are cosmetic (some providers refuse the query); probing decides if the file is usable
        Log.w(TAG, "describe $uri failed", e)
        InputFile(uri, uri.lastPathSegment ?: "input", 0)
    }

    fun clear() {
        val previous = opening
        opening = viewModelScope.launch {
            previous?.cancelAndJoin() // or the input would come back once it is read
            saved[KEY_URIS] = null
            _input.value = null
            _settings.value = null
        }
    }

    fun update(transform: (OutputSettings) -> OutputSettings) {
        val old = _settings.value ?: return kept.update { transform(queue.builder.usable(it)) }
        val new = transform(old)
        // What fits a song is no choice for the next video
        _input.value?.info?.video?.let { v -> kept.update { CommandBuilder.keep(it, old, new, v) } }
        _settings.value = new
    }

    /** What [reset] leads to */
    fun initialSettings(): OutputSettings = queue.builder.initial().let { s -> _input.value?.info?.let { queue.builder.adapt(s, it) } ?: s }

    fun reset() {
        kept.value = queue.builder.initial()
        val s = _settings.value ?: return
        _input.value?.info?.let { _settings.value = start(it).adapted.copy(startUs = s.startUs, endUs = s.endUs) }
    }

    /** The video of the input, or what stands in for it */
    private val source get() = _input.value?.info?.video ?: CommandBuilder.ANY_VIDEO

    fun setHeight(height: Int?) = update { s ->
        when (val v = s.video) {
            is VideoSettings.Encode -> s.copy(video = CommandBuilder.withHeight(v, height, source))
            is VideoSettings.Custom -> s.copy(video = v.copy(height = height))
            else -> s
        }
    }

    fun setFps(fps: Double?) = update { s ->
        when (val v = s.video) {
            is VideoSettings.Encode -> s.copy(video = v.copy(fps = fps))
            is VideoSettings.Custom -> s.copy(video = v.copy(fps = fps))
            else -> s
        }
    }

    /**
     * For [encodeVideo]: the settings as in [kept], and those of the file that was open, if any.
     * [kept] is null when the encoder only stood in for a copy
     */
    private class Encode(val kept: VideoSettings?, val shown: VideoSettings, val file: InputFile?)

    private var lastEncode: Encode? = null

    /** [video]: Copy or Disabled */
    fun stopEncodingVideo(video: VideoSettings) {
        val shown = settings.value.video
        if (shown.isEncoded) lastEncode = Encode((kept.value.video.takeIf { it.isEncoded } ?: chosen().video).takeIf { it.isEncoded }, shown, _input.value?.file?.takeIf { _settings.value != null })
        update { it.copy(video = video) }
    }

    /** From copying or leaving out to encoding, with what was used last */
    fun encodeVideo() {
        if (settings.value.video.isEncoded) return
        val input = _input.value
        val last = lastEncode
        val sameFile = last?.file != null && last.file == input?.file
        if (sameFile && last.kept == null) {
            // Now it is a choice, for the other files as well
            update { it.copy(video = last.shown) }
            _settings.value?.let { start = Start(kept.value, it) }
            return
        }
        val encode = kept.value.copy(video = kept.value.video.takeIf { it.isEncoded } ?: last?.kept ?: queue.builder.initial().video)
        kept.value = encode
        val info = input?.info ?: return
        _settings.update { s ->
            s?.copy(video = if (sameFile) last.shown else queue.builder.adapt(encode.copy(container = s.container), info).video)
        }
    }

    /** Picks the video codec. Defaults to the HW encoder when there is one */
    fun setVideoCodec(codec: VideoCodec) {
        update { s ->
            if ((s.video as? VideoSettings.Encode)?.encoder?.codec == codec) return@update s
            val height = s.video.height
            val encoder = VideoEncoder.forCodec(codec).let { list ->
                list.firstOrNull { it.hardware && hwFor(codec, height) != null } ?: list.first { !it.hardware }
            }
            s.copy(video = CommandBuilder.switchEncoder(s.video, encoder, source))
        }
    }

    fun setVideoEncoder(encoder: VideoEncoder) {
        update { s -> s.copy(video = CommandBuilder.switchEncoder(s.video, encoder, source)) }
    }

    fun updateVideo(transform: (VideoSettings.Encode) -> VideoSettings.Encode) = update { s ->
        (s.video as? VideoSettings.Encode)?.let { s.copy(video = transform(it)) } ?: s
    }

    fun setAudio(audio: AudioSettings) = update { it.copy(audio = audio) }

    private fun settingsJobs(): List<SettingsJob> {
        val input = _input.value ?: return emptyList()
        val info = input.info ?: return emptyList()
        val s = _settings.value ?: return emptyList()
        // Never run with the extra options silently dropped; the preview shows the parse error and disables Run
        val (extra, error) = tokenizeExtra(s.extraArgs)
        if (error != null) return emptyList()
        // Songs come last, so with one here all are
        return listOf(SettingsJob(input.file, info, s, extra)) + input.more.map { SettingsJob(it, null, chosen(), extra, forSong = !info.hasVideo) }
    }

    /** The settings on the screen, without what they had to become for the open file alone */
    private fun chosen(): OutputSettings {
        val s = _settings.value ?: return kept.value
        val video = _input.value?.info?.video ?: return s
        val start = start ?: return s
        return CommandBuilder.keep(start.chosen, start.adapted, s, video, all = true).copy(startUs = s.startUs, endUs = s.endUs, extraArgs = s.extraArgs)
    }

    /** Runs the settings with every chosen file, after the jobs that are there already */
    fun run() {
        if (_invalidFields.value.isEmpty()) queue.add(notPending(settingsJobs()))
    }

    fun retryWithSoftware(id: Long) = queue.retryWithSoftware(id)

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
            queue.add(notPending(commandJobs(command.value, _input.value)))
        }
    }

    /** A command with {in} runs once per chosen file */
    private fun commandJobs(command: String, input: Input?): List<CommandJob> {
        val needsInput = try {
            CommandTemplate(command).needsInput
        } catch (_: CommandLine.ParseException) {
            false // running it reports the error
        }
        return if (needsInput && input != null) input.files.map { CommandJob(command, it, input.info.takeIf { _ -> it == input.file }) }
        else listOf(CommandJob(command, null, null))
    }

    /** See [newJobs] */
    val commandAlreadyAdded: StateFlow<Boolean> = combine(command, _input, pending) { command, input, _ -> notPending(commandJobs(command, input)).isEmpty() }
        .flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val interrupted = queue.interrupted
    fun dismissInterrupted() = queue.dismissInterrupted()

    fun cancel(id: Long) = queue.cancel(id)
    fun remove(id: Long) = queue.remove(id)
    fun removeWaiting() = queue.removeWaiting()
    fun removeFinished() = queue.removeFinished()

    private fun tokenizeExtra(text: String): Pair<List<String>, CommandLine.ParseException?> = try {
        CommandLine.tokenize(text) to null
    } catch (e: CommandLine.ParseException) {
        emptyList<String>() to e
    }

    init {
        val uris = saved.get<ArrayList<Uri>>(KEY_URIS)
        val settings = saved.get<String>(KEY_SETTINGS)
        if (uris != null) read(uris, settings?.let(::decode))
        viewModelScope.launch { _settings.drop(1).collect { s -> saved[KEY_SETTINGS] = s?.let(::encode) } }
        viewModelScope.launch { kept.drop(1).collect { s -> prefs.edit().putString(KEY_SETTINGS, encode(s.copy(extraArgs = ""))).apply() } }
    }

    companion object {
        private const val TAG = "MffMain"
        const val ENCODERS_KEY = "-encoders"
        /** They are saved with the state of the activity, which must stay well below 1 MB */
        private const val MAX_FILES = 200
        private fun encode(s: OutputSettings) = Json.encodeToString(OutputSettings.serializer(), s)

        /** Null when they come from a version whose settings look different */
        private fun decode(text: String): OutputSettings? = try {
            Json.decodeFromString(OutputSettings.serializer(), text)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "settings not readable", e)
            null
        }

        private const val KEY_URIS = "uris"
        private const val KEY_SETTINGS = "settings"
    }
}
