@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package dev.materialffmpeg.app

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.materialffmpeg.preset.AudioEncoder
import dev.materialffmpeg.preset.AudioSettings
import dev.materialffmpeg.preset.AvOption
import dev.materialffmpeg.preset.CommandBuilder
import dev.materialffmpeg.preset.Compatibility
import dev.materialffmpeg.preset.Container
import dev.materialffmpeg.preset.EncoderEntry
import dev.materialffmpeg.preset.MediaInfo
import dev.materialffmpeg.preset.Note
import dev.materialffmpeg.preset.OutputSettings
import dev.materialffmpeg.preset.Problem
import dev.materialffmpeg.preset.RateMode
import dev.materialffmpeg.preset.VideoCodec
import dev.materialffmpeg.preset.VideoEncoder
import dev.materialffmpeg.preset.VideoSettings
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Main screen: input details -> output settings -> generated command -> run */
@Composable
fun HomeScreen(
    vm: MainViewModel, input: MainViewModel.Input?, job: JobState, onPick: () -> Unit, onRun: () -> Unit,
    onRetry: (SettingsJob) -> Unit, onCommand: () -> Unit, onLicense: () -> Unit,
) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val preview by vm.preview.collectAsStateWithLifecycle()
    val invalidFields by vm.invalidFields.collectAsStateWithLifecycle()

    Scaffold(
        bottomBar = {
            // A running job is shown even without an input: it outlives the screen that started it
            if (job is JobState.Running || (input?.info != null && settings != null)) {
                BottomBar(job, preview, fieldsValid = invalidFields.isEmpty(), onRun = onRun, onCancel = vm::cancel)
            }
        },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding().padding(horizontal = 16.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("FFmpeg", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                IconButton(onClick = onCommand) { Icon(TerminalIcon, contentDescription = stringResource(R.string.command)) }
                Box {
                    var menu by remember { mutableStateOf(false) }
                    IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, contentDescription = stringResource(R.string.more_options)) }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(text = { Text(stringResource(R.string.licenses)) }, onClick = { menu = false; onLicense() })
                    }
                }
            }

            input?.let { InputCard(it, removable = job !is JobState.Running, onPick = onPick, onClear = vm::clear) }
            when (job) {
                is JobState.Done -> DoneCard(job, vm::dismiss)
                is JobState.Failed -> FailedCard(job, vm.log.collectAsStateWithLifecycle().value, vm::dismiss, onRetry)
                else -> Unit
            }

            if (input == null) {
                Box(Modifier.fillMaxWidth().heightIn(min = 480.dp), contentAlignment = Alignment.Center) {
                    Button(
                        onClick = onPick,
                        enabled = job !is JobState.Running,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.height(ButtonDefaults.MediumContainerHeight),
                        contentPadding = ButtonDefaults.contentPaddingFor(ButtonDefaults.MediumContainerHeight),
                    ) { Text(stringResource(R.string.choose_input), style = ButtonDefaults.textStyleFor(ButtonDefaults.MediumContainerHeight)) }
                }
                return@Column
            }

            val info = input.info
            val s = settings
            if (info != null && s != null) {
                val enabled = job !is JobState.Running
                OutputGroup(vm, info, s, enabled)
                if (info.hasVideo && !s.container.audioOnly) VideoGroup(vm, info, s, enabled)
                if (info.hasAudio) AudioGroup(vm, info, s, enabled)
                RangeGroup(vm, info, s, enabled)
                preview?.let { CommandCard(it.command) { vm.editInCommand(); onCommand() } }
                Spacer(Modifier.height(8.dp))
            }
        }
    }
}

// --- Input ---------------------------------------------------------------------

@Composable
private fun InputCard(input: MainViewModel.Input, removable: Boolean, onPick: () -> Unit, onClear: () -> Unit) {
    Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Column(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 12.dp, bottom = 16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(input.file.name, style = MaterialTheme.typography.titleMedium, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).clickable(enabled = removable, onClick = onPick))
                if (input.probing) LoadingIndicator(Modifier.size(36.dp))
                if (removable) IconButton(onClick = onClear) { Icon(Icons.Default.Close, contentDescription = stringResource(R.string.close)) }
            }
            val info = input.info
            when {
                input.error != null -> Text(input.error.ifBlank { stringResource(R.string.could_not_read) }, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                info != null -> Column(Modifier.padding(end = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    StreamLine(stringResource(R.string.stream_format), listOfNotNull(
                        info.formatName.substringBefore(','),
                        formatDuration(info.durationUs),
                        formatSize(input.file.size).takeIf { input.file.size > 0 },
                        formatBitrate(info.bitRate).ifEmpty { null },
                    ).joinToString(" · "))
                    info.video?.let { StreamLine(stringResource(R.string.stream_video), it.detail()) }
                    info.audio.forEachIndexed { i, a ->
                        StreamLine(if (info.audio.size > 1) stringResource(R.string.stream_audio_n, i + 1) else stringResource(R.string.stream_audio), a.detail())
                    }
                    if (info.subtitles.size > 0) {
                        StreamLine(stringResource(R.string.stream_subtitles), pluralStringResource(R.plurals.subtitle_tracks, info.subtitles.size, info.subtitles.size))
                    }
                }
            }
        }
    }
}

@Composable
private fun StreamLine(label: String, value: String) {
    Row {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(56.dp).padding(top = 1.dp))
        Text(value, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
    }
}

// --- Output settings ------------------------------------------------------------------

@Composable
private fun OutputGroup(vm: MainViewModel, info: MediaInfo, s: OutputSettings, enabled: Boolean) {
    Group(stringResource(R.string.group_output)) {
        val options = Container.entries.filter { info.hasVideo || it.audioOnly || it == Container.MKV }
        val audioOnly = stringResource(R.string.container_audio_only)
        ChoiceRow(stringResource(R.string.container), s.container.label, options.map { it to if (it.audioOnly) audioOnly.format(it.label) else it.label }, enabled) { c ->
            vm.update { it.copy(container = c) }
        }
        TextRow(stringResource(R.string.extra_options), s.extraArgs, "-metadata title=…", enabled) { t -> vm.update { it.copy(extraArgs = t) } }
    }
}

@Composable
private fun VideoGroup(vm: MainViewModel, info: MediaInfo, s: OutputSettings, enabled: Boolean) {
    val v = info.video!!
    val hwResults by vm.hwResults.collectAsStateWithLifecycle()
    val hwTesting by vm.hwTesting.collectAsStateWithLifecycle()
    var picking by remember { mutableStateOf(false) }
    Group(stringResource(R.string.group_video)) {
        val codecLabel = when (val video = s.video) {
            VideoSettings.Copy -> stringResource(R.string.choice_copy_codec, codecName(v.codec))
            VideoSettings.Disabled -> stringResource(R.string.choice_none)
            is VideoSettings.Encode -> video.encoder.codec.label
            is VideoSettings.Custom -> video.encoder
        }
        ChoiceRow(
            stringResource(R.string.codec), codecLabel,
            listOf<Pair<VideoChoice, String>>(VideoChoice.Copy to stringResource(R.string.choice_copy)) +
                VideoCodec.entries.map { VideoChoice.Codec(it) to it.label } +
                (VideoChoice.Other to stringResource(R.string.choice_other_encoder)) + (VideoChoice.None to stringResource(R.string.choice_none_video)),
            enabled,
        ) { choice ->
            when (choice) {
                VideoChoice.Copy -> vm.setVideoCodec(null)
                VideoChoice.None -> vm.update { it.copy(video = VideoSettings.Disabled) }
                VideoChoice.Other -> picking = true
                is VideoChoice.Codec -> vm.setVideoCodec(choice.codec)
            }
        }
        if (picking) EncoderPickerDialog(vm, video = true, onDismiss = { picking = false }) { encoder ->
            picking = false
            vm.setCustomVideo(encoder)
        }

        when (val video = s.video) {
            is VideoSettings.Custom -> CustomVideoRows(vm, v, video, enabled) { picking = true }
            is VideoSettings.Encode -> {
                val e = video
                hwResults // the choices change with the self-test results
                val hw = vm.hwFor(e.encoder.codec, e.height)
                val encoders = VideoEncoder.forCodec(e.encoder.codec).filter { !it.hardware || hw != null }
                ChoiceRow(stringResource(R.string.encoder), e.encoder.ffName + if (e.encoder.hardware) " (HW)" else "",
                    encoders.map { it to it.ffName + if (it.hardware) " (HW · ${hw?.name})" else "" }, enabled, vm::setVideoEncoder)
                if (hwTesting) Note(stringResource(R.string.hw_testing))
                e.preset?.let { p ->
                    ChoiceRow(if (e.encoder == VideoEncoder.LIBVPX_VP9) "cpu-used" else "preset", p, e.encoder.presets.map { it to it }, enabled) { v2 ->
                        vm.updateVideo { it.copy(preset = v2) }
                    }
                }
                val modes = if (e.encoder.hardware) e.encoder.rateModes.filter { it in hw?.modes.orEmpty() } else e.encoder.rateModes
                ChoiceRow(stringResource(R.string.rate_control), e.mode.label, modes.map { it to it.label }, enabled) { m -> vm.updateVideo { it.copy(mode = m) } }
                when (e.mode) {
                    RateMode.CRF, RateMode.CQ -> NumberRow(
                        vm, if (e.mode == RateMode.CRF) "CRF" else stringResource(R.string.quality), e.quality, e.encoder.qualityRange,
                        "${e.encoder.qualityRange.first}–${e.encoder.qualityRange.last}", enabled,
                    ) { q -> vm.updateVideo { it.copy(quality = q) } }
                    else -> NumberRow(vm, stringResource(R.string.bitrate), e.bitrateKbps, 1..999_999, "kbps", enabled) { b -> vm.updateVideo { it.copy(bitrateKbps = b) } }
                }
                ScaleRows(v, e.height, e.fps, enabled, { h -> vm.updateVideo { it.copy(height = h) } }) { f -> vm.updateVideo { it.copy(fps = f) } }
                if (e.encoder.supports10Bit) {
                    SwitchRow("10bit (yuv420p10le)", e.tenBit, enabled) { b ->
                        vm.updateVideo { it.copy(tenBit = b) }
                    }
                }
                EncoderOptions(vm, e.encoder.ffName, e.options, enabled, vm::setVideoOptions)
            }
            else -> Unit
        }
    }
}

@Composable
private fun CustomVideoRows(vm: MainViewModel, v: dev.materialffmpeg.preset.VideoStream, c: VideoSettings.Custom, enabled: Boolean, onPick: () -> Unit) {
    LaunchedEffect(c.encoder) { vm.loadHelp(c.encoder) }
    val help = vm.helps.collectAsStateWithLifecycle().value[c.encoder]
    ClickRow(stringResource(R.string.encoder), c.encoder, enabled, onPick)
    OptionalNumberRow(vm, stringResource(R.string.bitrate_video), c.bitrateKbps, "kbps", enabled) { b -> vm.updateCustomVideo { it.copy(bitrateKbps = b) } }
    OptionalNumberRow(vm, stringResource(R.string.quality_q), c.quality, "", enabled) { q -> vm.updateCustomVideo { it.copy(quality = q) } }
    if (help != null && help.pixFmts.isNotEmpty()) {
        val auto = stringResource(R.string.choice_auto)
        ChoiceRow("pix_fmt", c.pixFmt ?: auto, listOf<Pair<String?, String>>(null to auto) + help.pixFmts.map { it to it }, enabled) { f ->
            vm.updateCustomVideo { it.copy(pixFmt = f) }
        }
    }
    ScaleRows(v, c.height, c.fps, enabled, { h -> vm.updateCustomVideo { it.copy(height = h) } }) { f -> vm.updateCustomVideo { it.copy(fps = f) } }
    EncoderOptions(vm, c.encoder, c.options, enabled, vm::setVideoOptions)
}

@Composable
private fun ScaleRows(v: dev.materialffmpeg.preset.VideoStream, height: Int?, fps: Double?, enabled: Boolean, onHeight: (Int?) -> Unit, onFps: (Double?) -> Unit) {
    val heights = listOf(2160, 1440, 1080, 720, 480, 360).filter { it < v.displayHeight }
    val source = stringResource(R.string.choice_source)
    ChoiceRow(stringResource(R.string.resolution),
        height?.let { "${CommandBuilder.outputSize(v, it).first}×$it" } ?: stringResource(R.string.choice_source_value, "${v.displayWidth}×${v.displayHeight}"),
        listOf<Pair<Int?, String>>(null to source) + heights.map { it to "${it}p" }, enabled, onHeight)
    val fpsOptions = listOf(60.0, 50.0, 30.0, 25.0, 24.0, 15.0).filter { it < v.fps - 0.01 }
    ChoiceRow(stringResource(R.string.frame_rate), fps?.let { formatFps(it) } ?: stringResource(R.string.choice_source_value, formatFps(v.fps)),
        listOf<Pair<Double?, String>>(null to source) + fpsOptions.map { it to formatFps(it) }, enabled, onFps)
}

@Composable
private fun AudioGroup(vm: MainViewModel, info: MediaInfo, s: OutputSettings, enabled: Boolean) {
    var picking by remember { mutableStateOf(false) }
    Group(stringResource(R.string.group_audio)) {
        val a = s.audio
        ChoiceRow(
            stringResource(R.string.codec),
            when (a) {
                AudioSettings.Copy -> stringResource(R.string.choice_copy); AudioSettings.Disabled -> stringResource(R.string.choice_none)
                is AudioSettings.Encode -> a.encoder.label; is AudioSettings.Custom -> a.encoder
            },
            listOf<Pair<AudioChoice, String>>(AudioChoice.Copy to stringResource(R.string.choice_copy)) +
                AudioEncoder.entries.map { AudioChoice.Encoder(it) to it.label } +
                (AudioChoice.Other to stringResource(R.string.choice_other_encoder)) + (AudioChoice.None to stringResource(R.string.choice_none_audio)),
            enabled,
        ) { choice ->
            when (choice) {
                AudioChoice.Copy -> vm.setAudio(AudioSettings.Copy)
                AudioChoice.None -> vm.setAudio(AudioSettings.Disabled)
                AudioChoice.Other -> picking = true
                is AudioChoice.Encoder -> vm.setAudio(AudioSettings.Encode(choice.encoder, choice.encoder.defaultKbps,
                    (a as? AudioSettings.Encode)?.channels?.takeIf { it <= Compatibility.maxChannels(choice.encoder) }))
            }
        }
        if (picking) EncoderPickerDialog(vm, video = false, onDismiss = { picking = false }) { encoder ->
            picking = false
            vm.setAudio(AudioSettings.Custom(encoder.name, encoder.experimental, channels = (a as? AudioSettings.Encode)?.channels))
        }
        val source = stringResource(R.string.choice_source)
        val channels = listOf<Pair<Int?, String>>(
            null to source, 1 to stringResource(R.string.channels_mono), 2 to stringResource(R.string.channels_stereo), 6 to "6ch (5.1)",
        )
        when (a) {
            is AudioSettings.Encode -> {
                if (!a.encoder.lossless) {
                    val range = CommandBuilder.audioBitrates(a, info, s.container)
                    ChoiceRow(stringResource(R.string.bitrate), "${a.bitrateKbps.coerceIn(range)} kbps",
                        listOf(32, 48, 64, 96, 128, 160, 192, 256, 320).filter { it in range }.map { it to "$it kbps" }, enabled) { b ->
                        vm.setAudio(a.copy(bitrateKbps = b))
                    }
                }
                ChoiceRow(stringResource(R.string.channels), a.channels?.let { "${it}ch" } ?: source,
                    channels.filter { (n, _) -> n == null || n <= Compatibility.maxChannels(a.encoder) }, enabled) { ch -> vm.setAudio(a.copy(channels = ch)) }
                EncoderOptions(vm, a.encoder.ffName, a.options, enabled, vm::setAudioOptions)
            }
            is AudioSettings.Custom -> {
                LaunchedEffect(a.encoder) { vm.loadHelp(a.encoder) }
                val help = vm.helps.collectAsStateWithLifecycle().value[a.encoder]
                ClickRow(stringResource(R.string.encoder), a.encoder, enabled) { picking = true }
                OptionalNumberRow(vm, stringResource(R.string.bitrate_audio), a.bitrateKbps, "kbps", enabled) { b -> vm.setAudio(a.copy(bitrateKbps = b)) }
                ChoiceRow(stringResource(R.string.channels), a.channels?.let { "${it}ch" } ?: source, channels, enabled) { ch -> vm.setAudio(a.copy(channels = ch)) }
                if (help != null && help.sampleRates.isNotEmpty()) {
                    ChoiceRow(stringResource(R.string.sample_rate), a.sampleRate?.let { "$it Hz" } ?: source,
                        listOf<Pair<Int?, String>>(null to source) + help.sampleRates.map { it to "$it Hz" }, enabled) { r ->
                        vm.setAudio(a.copy(sampleRate = r))
                    }
                }
                EncoderOptions(vm, a.encoder, a.options, enabled, vm::setAudioOptions)
            }
            else -> Unit
        }
    }
}

// --- Encoder-specific options (built from the AVOptions of -h encoder=name) -------------------

@Composable
private fun EncoderOptions(vm: MainViewModel, encoder: String, options: Map<String, String>, enabled: Boolean, onChange: (Map<String, String>) -> Unit) {
    LaunchedEffect(encoder) { vm.loadHelp(encoder) }
    val help = vm.helps.collectAsStateWithLifecycle().value[encoder]
    val loadError = vm.loadErrors.collectAsStateWithLifecycle().value[encoder]
    var adding by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<AvOption?>(null) }
    options.forEach { (k, value) ->
        Row(
            Modifier.fillMaxWidth().clickable(enabled = enabled) {
                editing = help?.options?.firstOrNull { it.name == k } ?: AvOption(k, "string", "", null, null, null, emptyList())
            }.padding(start = 16.dp).heightIn(min = 44.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("-$k", style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace, modifier = Modifier.weight(1f))
            Text(value, style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
            IconButton(onClick = { onChange(options - k) }, enabled = enabled) { Icon(Icons.Default.Close, contentDescription = stringResource(R.string.remove), Modifier.size(18.dp)) }
        }
    }
    ClickRow(
        stringResource(R.string.encoder_options, encoder),
        when {
            help != null -> stringResource(R.string.encoder_options_add, help.options.size)
            loadError != null -> stringResource(R.string.load_failed_retry)
            else -> stringResource(R.string.loading)
        },
        enabled && (help != null || loadError != null),
    ) { if (help != null) adding = true else vm.loadHelp(encoder) }
    if (help == null && loadError != null) Note(loadError)

    if (adding && help != null) {
        SearchDialog(
            title = stringResource(R.string.encoder_options, encoder),
            items = help.options.filter { it.name !in options },
            key = { it.name },
            matches = { o, q -> o.name.contains(q, true) || o.help.contains(q, true) },
            onDismiss = { adding = false },
            onPick = { adding = false; editing = it },
        ) { o ->
            Text("-${o.name}  <${o.type}>", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium)
            val sub = listOfNotNull(o.help.ifEmpty { null }, o.default?.let { stringResource(R.string.default_value, it) }).joinToString(" · ")
            if (sub.isNotEmpty()) Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    editing?.let { o ->
        OptionEditDialog(o, options[o.name], onDismiss = { editing = null }) { value ->
            editing = null
            onChange(options + (o.name to value))
        }
    }
}

@Composable
private fun OptionEditDialog(o: AvOption, current: String?, onDismiss: () -> Unit, onSet: (String) -> Unit) {
    var text by remember(o) { mutableStateOf(current ?: o.default.orEmpty()) }
    val choices = o.constants.ifEmpty { if (o.type == "boolean") listOf("1" to "true", "0" to "false") else emptyList() }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("-${o.name}", fontFamily = FontFamily.Monospace) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (o.help.isNotEmpty()) Text(o.help, style = MaterialTheme.typography.bodyMedium)
                Text(
                    listOfNotNull(
                        "<${o.type}>",
                        o.min?.let { stringResource(R.string.value_range, it, o.max.orEmpty()) },
                        o.default?.let { stringResource(R.string.default_value, it) },
                    ).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                choices.forEach { (name, desc) ->
                    Row(Modifier.fillMaxWidth().clickable { text = name }.heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = text == name, onClick = { text = name })
                        Text(name, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium)
                        if (desc.isNotEmpty()) Text("  $desc", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                OutlinedTextField(text, { text = it }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace))
            }
        },
        confirmButton = { TextButton(onClick = { onSet(text.trim()) }, enabled = text.isNotBlank()) { Text(stringResource(R.string.set)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

/** Picks from the ffmpeg -encoders list (mediacodec is left out: HW is handled under "Codec") */
@Composable
private fun EncoderPickerDialog(vm: MainViewModel, video: Boolean, onDismiss: () -> Unit, onPick: (EncoderEntry) -> Unit) {
    LaunchedEffect(Unit) { vm.loadEncoders() }
    val all by vm.encoders.collectAsStateWithLifecycle()
    val loadError = vm.loadErrors.collectAsStateWithLifecycle().value[MainViewModel.ENCODERS_KEY]
    val list = all.filter { if (video) it.isVideo && !it.isHardware else it.isAudio }
    SearchDialog(
        title = stringResource(if (video) R.string.video_encoders else R.string.audio_encoders, list.size),
        items = list,
        loading = all.isEmpty() && loadError == null,
        error = loadError,
        key = { it.name },
        matches = { e, q -> e.name.contains(q, true) || e.description.contains(q, true) },
        onDismiss = onDismiss,
        onPick = onPick,
    ) { e ->
        Text(e.name + if (e.experimental) "  " + stringResource(R.string.experimental) else "", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium)
        Text(e.description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun <T> SearchDialog(
    title: String, items: List<T>, key: (T) -> String, matches: (T, String) -> Boolean,
    onDismiss: () -> Unit, onPick: (T) -> Unit,
    loading: Boolean = false, error: String? = null,
    row: @Composable (T) -> Unit,
) {
    var query by remember { mutableStateOf("") }
    val shown = if (query.isBlank()) items else items.filter { matches(it, query.trim()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(query, { query = it }, singleLine = true, placeholder = { Text(stringResource(R.string.search)) }, modifier = Modifier.fillMaxWidth())
                when {
                    error != null -> Text(stringResource(R.string.load_failed, error), color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodyMedium)
                    loading -> Box(Modifier.fillMaxWidth().height(120.dp), contentAlignment = Alignment.Center) { LoadingIndicator() }
                }
                LazyColumn(Modifier.heightIn(max = 420.dp)) {
                    items(shown, key = key) { item ->
                        Column(Modifier.fillMaxWidth().clickable { onPick(item) }.padding(vertical = 8.dp)) { row(item) }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) } },
    )
}

@Composable
private fun RangeGroup(vm: MainViewModel, info: MediaInfo, s: OutputSettings, enabled: Boolean) {
    Group(stringResource(R.string.group_range)) {
        TimeRow(vm, stringResource(R.string.range_start), s.startUs, "0", enabled) { t -> vm.update { it.copy(startUs = t) } }
        TimeRow(vm, stringResource(R.string.range_end), s.endUs, formatTime(info.durationUs), enabled) { t -> vm.update { it.copy(endUs = t) } }
    }
}

// --- Command --------------------------------------------------------------------

@Composable
private fun CommandCard(command: String, onEdit: () -> Unit) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    Group(stringResource(R.string.group_command)) {
        SelectionContainer {
            Text(command, fontFamily = FontFamily.Monospace, fontSize = 12.sp, lineHeight = 16.sp,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
        }
        Row(Modifier.padding(horizontal = 8.dp)) {
            TextButton(onClick = { scope.launch { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("ffmpeg", command))) } }) { Text(stringResource(R.string.copy)) }
            TextButton(onClick = onEdit) { Text(stringResource(R.string.edit_and_run)) }
        }
    }
}

@Composable
private fun BottomBar(job: JobState, preview: MainViewModel.Preview?, fieldsValid: Boolean, onRun: () -> Unit, onCancel: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.navigationBarsPadding().padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (job is JobState.Running) {
                val f = job.fraction
                if (f != null) LinearWavyProgressIndicator(progress = { f }, modifier = Modifier.fillMaxWidth())
                else LinearWavyProgressIndicator(Modifier.fillMaxWidth())
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val left = job.etaSec?.let { stringResource(R.string.time_left, formatDuration(it * 1_000_000)) }
                    val label = job.label ?: stringResource(if (job.saving) R.string.saving else R.string.preparing)
                    val stalled = stringResource(R.string.stalled)
                    Text(
                        buildList {
                            f?.let { add("${(it * 100).toInt()}%") }
                            if (job.speed > 0) add("%.2f×".format(job.speed))
                            left?.let(::add)
                            add(label)
                            if (job.stalled) add(stalled)
                        }.joinToString(" · "),
                        style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace, modifier = Modifier.weight(1f),
                    )
                    OutlinedButton(onClick = onCancel, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.cancel)) }
                }
            } else {
                preview?.notes?.forEach { Text(noteText(it), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall) }
                if (!fieldsValid) Text(stringResource(R.string.problem_invalid_field), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                preview?.problems?.forEach { Text(problemText(it), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                preview?.extraOptionsError?.let {
                    Text(stringResource(R.string.problem_extra_options, unterminatedText(it)), color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall)
                }
                Button(
                    onClick = onRun,
                    enabled = preview != null && preview.runnable && fieldsValid,
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier.fillMaxWidth().height(ButtonDefaults.MediumContainerHeight),
                    contentPadding = ButtonDefaults.contentPaddingFor(ButtonDefaults.MediumContainerHeight),
                ) { Text(stringResource(R.string.run), style = ButtonDefaults.textStyleFor(ButtonDefaults.MediumContainerHeight)) }
            }
        }
    }
}

// --- Results ---------------------------------------------------------------------

@Composable
private fun DoneCard(job: JobState.Done, onDismiss: () -> Unit) {
    val context = LocalContext.current
    Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.primaryContainer) {
        Column(Modifier.fillMaxWidth().padding(start = 20.dp, end = 12.dp, top = 16.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val done = stringResource(R.string.done)
            Text(
                buildList {
                    add(done)
                    if (job.inputSize > 0 && job.outputSize > 0) add("${formatSize(job.inputSize)} → ${formatSize(job.outputSize)} (${job.outputSize * 100 / job.inputSize}%)")
                    else if (job.outputSize > 0) add(formatSize(job.outputSize))
                    add(formatDuration(job.elapsedMs * 1000))
                }.joinToString(" · "),
                style = MaterialTheme.typography.titleSmall,
            )
            val uri = job.outputs.firstOrNull()
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (uri != null && !job.isSet) {
                    Button(onClick = { share(context, job.outputs, job.mime) }, shapes = ButtonDefaults.shapes()) {
                        Icon(Icons.Default.Share, null, Modifier.size(ButtonDefaults.IconSize))
                        Spacer(Modifier.size(ButtonDefaults.IconSpacing)); Text(stringResource(R.string.share))
                    }
                    FilledTonalButton(onClick = { open(context, uri, job.mime) }, shapes = ButtonDefaults.shapes()) {
                        Icon(Icons.Default.PlayArrow, null, Modifier.size(ButtonDefaults.IconSize))
                        Spacer(Modifier.size(ButtonDefaults.IconSpacing)); Text(stringResource(R.string.open))
                    }
                }
                Spacer(Modifier.weight(1f))
                IconButton(onClick = onDismiss) { Icon(Icons.Default.Close, contentDescription = stringResource(R.string.close)) }
            }
        }
    }
}

@Composable
private fun FailedCard(job: JobState.Failed, log: List<String>, onDismiss: () -> Unit, onRetry: (SettingsJob) -> Unit) {
    Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.errorContainer) {
        Column(Modifier.fillMaxWidth().padding(start = 20.dp, end = 12.dp, top = 16.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(job.message, style = MaterialTheme.typography.titleSmall)
            if (log.isNotEmpty()) SelectionContainer {
                Text(log.takeLast(8).joinToString("\n"), fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 14.sp)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                job.softwareRetry?.let { retry ->
                    FilledTonalButton(onClick = { onRetry(retry) }, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.retry_software)) }
                }
                Spacer(Modifier.weight(1f))
                IconButton(onClick = onDismiss) { Icon(Icons.Default.Close, contentDescription = stringResource(R.string.close)) }
            }
        }
    }
}

@Composable
internal fun unterminatedText(e: dev.materialffmpeg.command.CommandLine.ParseException): String =
    stringResource(R.string.unterminated_quote, e.quote.toString())

@Composable
private fun noteText(n: Note): String = when (n) {
    is Note.SubtitlesDropped -> stringResource(R.string.note_subtitles_dropped, n.container.label, n.codecs.joinToString())
    is Note.AudioDropped -> if (n.undecodable) stringResource(R.string.note_audio_undecodable, n.codecs.joinToString()) else stringResource(R.string.note_audio_single)
    Note.OtherVideoDropped -> stringResource(R.string.note_video_single)
    Note.CoverDropped -> stringResource(R.string.note_cover_dropped)
}

@Composable
private fun problemText(p: Problem): String = when (p) {
    Problem.NoStreams -> stringResource(R.string.problem_no_streams)
    is Problem.CannotCopy -> stringResource(R.string.problem_cannot_copy, p.container.label, p.codecs.joinToString())
    is Problem.NotAllowed -> stringResource(R.string.problem_not_allowed, p.container.label, p.codec)
    Problem.EndBeforeStart -> stringResource(R.string.problem_end_before_start)
    is Problem.NoTenBit -> stringResource(R.string.problem_no_ten_bit, p.encoder)
    is Problem.NoHardwareEncoder -> stringResource(R.string.problem_no_hw_encoder, p.codec.label, p.width, p.height, p.mode.label)
}

// --- Building blocks ---------------------------------------------------------------------

@Composable
private fun Group(title: String, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(title, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(start = 16.dp, top = 4.dp))
        Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainer) {
            Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) { content() }
        }
    }
}

/** A label and value row. Tapping it opens a menu of choices */
@Composable
private fun <T> ChoiceRow(label: String, value: String, options: List<Pair<T, String>>, enabled: Boolean, onSelect: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        Row(
            Modifier.fillMaxWidth().clickable(enabled, role = Role.DropdownList) { open = true }.padding(start = 16.dp, end = 8.dp).heightIn(min = 48.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
            Text(value, style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace,
                color = if (enabled) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.outline,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1.4f, fill = false))
            Icon(Icons.Default.ArrowDropDown, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEach { (v, text) ->
                DropdownMenuItem(text = { Text(text, fontFamily = FontFamily.Monospace) }, onClick = { open = false; onSelect(v) })
            }
        }
    }
}

/**
 * A text field for a value. While it is edited the text is left as typed (rewriting "1:3" to "1:03" would put the next
 * digit in the wrong place); it takes the standard form when the focus leaves. A text that [parse] refuses is marked,
 * and nothing can be run meanwhile.
 */
@Composable
private fun <T> FieldRow(
    vm: MainViewModel, label: String, value: T, format: (T) -> String, parse: (String) -> Result<T>, enabled: Boolean,
    suffix: String = "", placeholder: String = "", keyboard: KeyboardType = KeyboardType.Number, onChange: (T) -> Unit,
) {
    val suffixText: (@Composable () -> Unit)? = if (suffix.isEmpty()) null else { { Text(suffix, style = MaterialTheme.typography.bodySmall) } }
    val id = remember(label) { Any() } // the same row can turn into another field (CRF, quality)
    var editing by remember(label) { mutableStateOf<String?>(null) }
    val text = editing ?: format(value)
    // Changed elsewhere (another encoder was picked) while the field still has the focus. The value follows the typing a
    // moment later, hence the delay
    LaunchedEffect(value, editing) {
        delay(300)
        editing?.let { t -> parse(t).onSuccess { if (it != value) editing = null } }
    }
    val invalid = editing?.let { parse(it).isFailure } == true
    LaunchedEffect(id, invalid) { vm.setFieldValid(id, !invalid) }
    DisposableEffect(id) { onDispose { vm.setFieldValid(id, true) } }
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        // Read as the name of the field below, so not on its own
        Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f).clearAndSetSemantics {})
        OutlinedTextField(
            value = text,
            onValueChange = { t -> editing = t; parse(t).onSuccess(onChange) },
            enabled = enabled,
            singleLine = true,
            isError = invalid,
            placeholder = { Text(placeholder, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium) },
            textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
            suffix = suffixText,
            keyboardOptions = KeyboardOptions(keyboardType = keyboard),
            modifier = Modifier.width(168.dp).semantics { contentDescription = label }.onFocusChanged { if (!it.isFocused) editing = null },
        )
    }
}

private fun parseNumber(text: String, range: IntRange) =
    asciiNumber(text).trim().toIntOrNull()?.takeIf { it in range }?.let { Result.success(it) } ?: Result.failure(NumberFormatException(text))

@Composable
private fun NumberRow(vm: MainViewModel, label: String, value: Int, range: IntRange, suffix: String, enabled: Boolean, onChange: (Int) -> Unit) =
    FieldRow(vm, label, value, Int::toString, { parseNumber(it, range) }, enabled, suffix, onChange = onChange)

/** Empty = not set */
@Composable
private fun OptionalNumberRow(vm: MainViewModel, label: String, value: Int?, suffix: String, enabled: Boolean, onChange: (Int?) -> Unit) =
    FieldRow<Int?>(vm, label, value, { it?.toString().orEmpty() }, { if (it.isBlank()) Result.success(null) else parseNumber(it, 0..999_999) },
        enabled, suffix, stringResource(R.string.choice_auto), onChange = onChange)

/** Empty = not set */
@Composable
private fun TimeRow(vm: MainViewModel, label: String, valueUs: Long?, placeholder: String, enabled: Boolean, onChange: (Long?) -> Unit) =
    FieldRow<Long?>(vm, label, valueUs, { it?.let(::formatTime).orEmpty() },
        { t -> if (t.isBlank()) Result.success(null) else parseTime(t)?.let { Result.success(it) } ?: Result.failure(NumberFormatException(t)) },
        enabled, placeholder = placeholder, keyboard = KeyboardType.Text, onChange = onChange)

@Composable
private fun TextRow(label: String, value: String, placeholder: String, enabled: Boolean, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        enabled = enabled,
        label = { Text(label) },
        placeholder = { Text(placeholder, fontFamily = FontFamily.Monospace) },
        textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
    )
}

@Composable
private fun ClickRow(label: String, value: String, enabled: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(enabled, role = Role.Button, onClick = onClick).padding(horizontal = 16.dp).heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        Text(value, style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace,
            color = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1.4f, fill = false))
    }
}

@Composable
private fun Note(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp))
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onChange).padding(start = 16.dp, end = 16.dp).heightIn(min = 52.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}

/** Menu choices: tells "Copy" and "None" apart from codecs */
private sealed interface VideoChoice {
    data object Copy : VideoChoice
    data object None : VideoChoice
    data object Other : VideoChoice
    data class Codec(val codec: VideoCodec) : VideoChoice
}

private sealed interface AudioChoice {
    data object Copy : AudioChoice
    data object None : AudioChoice
    data object Other : AudioChoice
    data class Encoder(val encoder: AudioEncoder) : AudioChoice
}

private fun share(context: android.content.Context, uris: List<Uri>, mime: String) {
    val send = if (uris.size == 1) Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0])
    else Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
    // The chooser passes the read permission on for the URIs in the clip data
    send.clipData = ClipData.newRawUri(null, uris[0]).apply { uris.drop(1).forEach { addItem(ClipData.Item(it)) } }
    context.startActivity(Intent.createChooser(send.setType(mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), null))
}

private fun open(context: android.content.Context, uri: Uri, mime: String) {
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    } catch (_: ActivityNotFoundException) {
        // No viewer for this type: say so instead of doing nothing
        Toast.makeText(context, context.getString(R.string.no_app_to_open, mime), Toast.LENGTH_LONG).show()
    }
}
