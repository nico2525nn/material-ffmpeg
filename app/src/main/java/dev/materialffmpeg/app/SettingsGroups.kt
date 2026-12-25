@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package dev.materialffmpeg.app

import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.materialffmpeg.preset.AudioEncoder
import dev.materialffmpeg.preset.AudioSettings
import dev.materialffmpeg.preset.AvOption
import dev.materialffmpeg.preset.CommandBuilder
import dev.materialffmpeg.preset.Compatibility
import dev.materialffmpeg.preset.Container
import dev.materialffmpeg.preset.EncoderHelp
import dev.materialffmpeg.preset.MediaInfo
import dev.materialffmpeg.preset.OutputSettings
import dev.materialffmpeg.preset.RateMode
import dev.materialffmpeg.preset.VideoCodec
import dev.materialffmpeg.preset.VideoEncoder
import dev.materialffmpeg.preset.VideoSettings
import dev.materialffmpeg.preset.VideoStream

private enum class StreamMode { ENCODE, COPY, NONE }

@Composable
private fun modes() = listOf(
    Option(StreamMode.ENCODE, stringResource(R.string.encode)), Option(StreamMode.COPY, stringResource(R.string.choice_copy)),
    Option(StreamMode.NONE, stringResource(R.string.choice_none)),
)

@Composable
fun OutputGroup(vm: MainViewModel, info: MediaInfo, s: OutputSettings, changed: Boolean) {
    val reset: @Composable () -> Unit = { TextButton(onClick = vm::reset) { Text(stringResource(R.string.reset)) } }
    Group(stringResource(R.string.group_output), action = reset.takeIf { changed }) {
        item("container") { shapes ->
            val groups = Container.entries.filter { info.hasVideo || it.audioOnly || it == Container.MKV }.groupBy { it.audioOnly }.values
            ChoiceItem(shapes, stringResource(R.string.container), s.container.label, groups.map { g -> g.map { it to it.label } }, s.container) { c ->
                vm.update { it.copy(container = c) }
            }
        }
    }
}

private enum class EncoderKind { HARDWARE, SOFTWARE, OTHER }

/** [known]: a file is open, and [info] is about it */
@Composable
fun VideoGroup(vm: MainViewModel, info: MediaInfo, s: OutputSettings, known: Boolean) {
    val v = info.video!!
    val hwResults by vm.hwResults.collectAsStateWithLifecycle()
    val hwTesting by vm.hwTesting.collectAsStateWithLifecycle()
    val pipeline = vm.preview.collectAsStateWithLifecycle().value?.pipeline
    var picking by rememberSaveable { mutableStateOf(false) }
    if (picking) EncoderPickerDialog(vm, video = true, onDismiss = { picking = false }) { picking = false; vm.setCustomVideo(it) }

    val e = s.video as? VideoSettings.Encode
    val c = s.video as? VideoSettings.Custom
    val name = e?.encoder?.ffName ?: c?.encoder
    val height = e?.height ?: c?.height
    val fps = e?.fps ?: c?.fps
    hwResults // the choices change with the self-test results
    val hw = e?.let { vm.hwFor(it.encoder.codec, it.height) }
    val options = name?.let { encoderOptions(vm, it, e?.options ?: c?.options.orEmpty(), vm::setVideoOptions) }

    Group(stringResource(R.string.group_video)) {
        item("mode") { shapes ->
            ButtonsItem(shapes, null, modes(), when (s.video) { VideoSettings.Copy -> StreamMode.COPY; VideoSettings.Disabled -> StreamMode.NONE; else -> StreamMode.ENCODE }, { mode ->
                when (mode) {
                    StreamMode.ENCODE -> vm.encodeVideo()
                    StreamMode.COPY -> vm.stopEncodingVideo(VideoSettings.Copy)
                    StreamMode.NONE -> vm.stopEncodingVideo(VideoSettings.Disabled)
                }
            })
        }
        if (name == null) return@Group
        item("codec") { shapes ->
            ButtonsItem(shapes, stringResource(R.string.codec), VideoCodec.entries.map { codec ->
                val hardware = vm.hwFor(codec, height) != null
                Option(codec, codec.label, BoltIcon.takeIf { hardware }, codec.label + if (hardware) " HW" else "")
            }, e?.encoder?.codec, vm::setVideoCodec)
        }
        item("encoder") { shapes ->
            val encoders = e?.let { VideoEncoder.forCodec(it.encoder.codec) }.orEmpty()
            ButtonsItem(
                shapes, stringResource(R.string.encoder),
                listOf(
                    Option(EncoderKind.HARDWARE, "HW", BoltIcon, enabled = hw != null || e?.encoder?.hardware == true), Option(EncoderKind.SOFTWARE, "SW", CodeIcon, enabled = e != null),
                    Option(EncoderKind.OTHER, stringResource(R.string.choice_other_encoder)),
                ),
                if (e == null) EncoderKind.OTHER else if (e.encoder.hardware) EncoderKind.HARDWARE else EncoderKind.SOFTWARE,
                { kind -> if (kind == EncoderKind.OTHER) picking = true else vm.setVideoEncoder(encoders.first { it.hardware == (kind == EncoderKind.HARDWARE) }) },
            ) {
                if (pipeline != null) PipelineBadges(pipeline, Modifier.padding(vertical = 4.dp))
                else CodeText(name)
                if (hwTesting) Text(stringResource(R.string.hw_testing), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (e != null) encodeItems(vm, e, v, known, if (e.encoder.hardware) e.encoder.rateModes.filter { it in hw?.modes.orEmpty() } else e.encoder.rateModes)
        if (c != null) customItems(vm, c, options?.help)
        scaleItems(v.takeIf { known }, height, fps, vm::setHeight, vm::setFps)
        // The HW encoder needs a source with 10 bits. The rest can be changed here, so it is a message
        if (e != null && (e.tenBit || e.encoder.supports10Bit || (e.encoder.supports10BitDirect && hw?.directTenBit == true && v.isTenBit))) {
            item("tenBit") { shapes -> SwitchItem(shapes, "10bit", "yuv420p10le", e.tenBit) { b -> vm.updateVideo { it.copy(tenBit = b) } } }
        }
        options?.addTo(this)
    }
}

private fun GroupScope.encodeItems(vm: MainViewModel, e: VideoSettings.Encode, v: VideoStream, known: Boolean, modes: List<RateMode>) {
    e.preset?.let { p ->
        item("preset") { shapes ->
            ChoiceItem(shapes, if (e.encoder == VideoEncoder.LIBVPX_VP9) "cpu-used" else "preset", p, listOf(e.encoder.presets.map { it to it }), p) { new ->
                vm.updateVideo { it.copy(preset = new) }
            }
        }
    }
    item("rate") { shapes ->
        ButtonsItem(shapes, stringResource(R.string.rate_control), modes.map { Option(it, it.label) }, e.mode, { m -> vm.updateVideo { it.copy(mode = m) } })
    }
    when {
        e.mode == RateMode.CRF || e.mode == RateMode.CQ -> item("quality") { shapes ->
            SliderItem(shapes, if (e.mode == RateMode.CRF) "CRF" else stringResource(R.string.quality), e.quality, e.encoder.qualityRange) { q -> vm.updateVideo { it.copy(quality = q) } }
        }
        known -> item("bitrate") { shapes ->
            NumberItem(shapes, vm, stringResource(R.string.bitrate), e.bitrateKbps, 1..999_999, "kbps") { b -> vm.updateVideo { it.copy(bitrateKbps = b) } }
        }
        // Without a file there is no estimate yet
        else -> item("autoBitrate") { shapes ->
            OptionalNumberItem(shapes, vm, stringResource(R.string.bitrate), e.bitrateKbps.takeIf { !CommandBuilder.hasDefaultBitrate(e, v) }, "kbps", 1) { b ->
                vm.updateVideo { it.copy(bitrateKbps = b ?: CommandBuilder.defaultEncode(it.encoder, v, it.height).bitrateKbps) }
            }
        }
    }
}

private fun GroupScope.customItems(vm: MainViewModel, c: VideoSettings.Custom, help: EncoderHelp?) {
    item("customBitrate") { shapes -> OptionalNumberItem(shapes, vm, stringResource(R.string.bitrate_video), c.bitrateKbps, "kbps") { b -> vm.updateCustomVideo { it.copy(bitrateKbps = b) } } }
    item("customQuality") { shapes -> OptionalNumberItem(shapes, vm, stringResource(R.string.quality_q), c.quality, "") { q -> vm.updateCustomVideo { it.copy(quality = q) } } }
    if (help != null && help.pixFmts.isNotEmpty()) item("pixFmt") { shapes ->
        val auto = stringResource(R.string.choice_auto)
        ChoiceItem(shapes, "pix_fmt", c.pixFmt ?: auto, listOf(listOf<Pair<String?, String>>(null to auto), help.pixFmts.map { it to it }), c.pixFmt) { f ->
            vm.updateCustomVideo { it.copy(pixFmt = f) }
        }
    }
}

/** [v]: null while no file is open. Every size is offered then, and one that turns out too large for the file is not used */
private fun GroupScope.scaleItems(v: VideoStream?, height: Int?, fps: Double?, onHeight: (Int?) -> Unit, onFps: (Double?) -> Unit) {
    item("height") { shapes ->
        val heights = listOf(2160, 1440, 1080, 720, 480, 360).filter { v == null || it < v.displayHeight }
        val source = if (v == null) stringResource(R.string.choice_source) else stringResource(R.string.choice_source_value, "${v.displayWidth}×${v.displayHeight}")
        fun text(h: Int) = if (v == null) "${h}p" else "${CommandBuilder.outputSize(v, h).first}×$h"
        ChoiceItem(shapes, stringResource(R.string.resolution), height?.let(::text) ?: source,
            listOf(listOf<Pair<Int?, String>>(null to source), heights.map { it to text(it) }).filter { it.isNotEmpty() }, height, onHeight)
    }
    item("fps") { shapes ->
        val rates = listOf(60.0, 50.0, 30.0, 25.0, 24.0, 15.0).filter { v == null || it < v.fps - 0.01 }
        val source = if (v == null) stringResource(R.string.choice_source) else stringResource(R.string.choice_source_value, formatFps(v.fps))
        ChoiceItem(shapes, stringResource(R.string.frame_rate), fps?.let(::formatFps) ?: source,
            listOf(listOf<Pair<Double?, String>>(null to source), rates.map { it to formatFps(it) }).filter { it.isNotEmpty() }, fps, onFps)
    }
}

@Composable
fun AudioGroup(vm: MainViewModel, info: MediaInfo, s: OutputSettings) {
    var picking by rememberSaveable { mutableStateOf(false) }
    val a = s.audio
    val e = a as? AudioSettings.Encode
    val c = a as? AudioSettings.Custom
    val channelCount = e?.channels ?: c?.channels
    if (picking) EncoderPickerDialog(vm, video = false, onDismiss = { picking = false }) { encoder ->
        picking = false
        vm.setAudio(AudioSettings.Custom(encoder.name, encoder.experimental, channels = channelCount))
    }
    val name = e?.encoder?.ffName ?: c?.encoder
    val options = name?.let { encoderOptions(vm, it, e?.options ?: c?.options.orEmpty(), vm::setAudioOptions) }

    Group(stringResource(R.string.group_audio)) {
        item("mode") { shapes ->
            ButtonsItem(shapes, null, modes(), when (a) { AudioSettings.Copy -> StreamMode.COPY; AudioSettings.Disabled -> StreamMode.NONE; else -> StreamMode.ENCODE }, { mode ->
                when (mode) {
                    StreamMode.ENCODE -> if (name == null) CommandBuilder.audioEncoderFor(s.container).let { vm.setAudio(AudioSettings.Encode(it, it.defaultKbps)) }
                    StreamMode.COPY -> vm.setAudio(AudioSettings.Copy)
                    StreamMode.NONE -> vm.setAudio(AudioSettings.Disabled)
                }
            })
        }
        if (name == null) return@Group
        item("codec") { shapes ->
            ChoiceItem<AudioEncoder?>(shapes, stringResource(R.string.codec), e?.encoder?.label ?: name,
                listOf(AudioEncoder.entries.map { it to it.label }, listOf(null to stringResource(R.string.choice_other_encoder))), e?.encoder) { encoder ->
                if (encoder == null) picking = true
                else if (encoder != e?.encoder) vm.setAudio(AudioSettings.Encode(encoder, encoder.defaultKbps, channelCount?.takeIf { it <= Compatibility.maxChannels(encoder) }))
            }
        }
        if (e != null && !e.encoder.lossless) item("bitrate") { shapes ->
            val range = CommandBuilder.audioBitrates(e, info, s.container)
            val kbps = e.bitrateKbps.coerceIn(range)
            ChoiceItem(shapes, stringResource(R.string.bitrate), "$kbps kbps",
                listOf(listOf(32, 48, 64, 96, 128, 160, 192, 256, 320).filter { it in range }.map { it to "$it kbps" }), kbps) { b -> vm.setAudio(e.copy(bitrateKbps = b)) }
        }
        if (c != null) item("customBitrate") { shapes ->
            OptionalNumberItem(shapes, vm, stringResource(R.string.bitrate_audio), c.bitrateKbps, "kbps") { b -> vm.setAudio(c.copy(bitrateKbps = b)) }
        }
        item("channels") { shapes ->
            val source = stringResource(R.string.choice_source)
            val choices = listOf(1 to stringResource(R.string.channels_mono), 2 to stringResource(R.string.channels_stereo), 6 to "6ch (5.1)")
                .filter { (n, _) -> e == null || n <= Compatibility.maxChannels(e.encoder) }
            ChoiceItem(shapes, stringResource(R.string.channels), choices.firstOrNull { it.first == channelCount }?.second ?: source,
                listOf(listOf<Pair<Int?, String>>(null to source), choices), channelCount) { n ->
                vm.setAudio(e?.copy(channels = n) ?: c!!.copy(channels = n))
            }
        }
        val rates = options?.help?.sampleRates.orEmpty()
        if (c != null && rates.isNotEmpty()) item("sampleRate") { shapes ->
            val source = stringResource(R.string.choice_source)
            ChoiceItem(shapes, stringResource(R.string.sample_rate), c.sampleRate?.let { "$it Hz" } ?: source,
                listOf(listOf<Pair<Int?, String>>(null to source), rates.map { it to "$it Hz" }), c.sampleRate) { r -> vm.setAudio(c.copy(sampleRate = r)) }
        }
        options?.addTo(this)
    }
}

/** The options of one encoder that have been set, and an item to add more. They are built from the AVOptions of -h encoder=name */
private class EncoderOptions(
    private val encoder: String, private val options: Map<String, String>, val help: EncoderHelp?, private val error: String?,
    private val onEdit: (String) -> Unit, private val onRemove: (String) -> Unit, private val onAdd: () -> Unit,
) {
    fun addTo(group: GroupScope) {
        options.forEach { (name, value) ->
            group.item("-$name") { shapes ->
                SegmentedListItem(
                    onClick = { onEdit(name) }, shapes = shapes,
                    supportingContent = { ValueText(value) },
                    trailingContent = { IconButton(onClick = { onRemove(name) }) { Icon(Icons.Default.Close, contentDescription = stringResource(R.string.remove)) } },
                ) { Text("-$name", fontFamily = FontFamily.Monospace) }
            }
        }
        group.item("options") { shapes ->
            SegmentedListItem(
                onClick = onAdd, shapes = shapes, enabled = help != null || error != null,
                supportingContent = {
                    ValueText(when {
                        help != null -> stringResource(R.string.encoder_options_add, help.options.size)
                        error != null -> stringResource(R.string.load_failed_retry) + " · " + error
                        else -> stringResource(R.string.loading)
                    }, maxLines = 3)
                },
                trailingContent = { Icon(Icons.Default.Add, contentDescription = null) },
            ) { Text(stringResource(R.string.encoder_options, encoder)) }
        }
    }
}

/** Loads the options of [encoder] and shows the dialogs for them */
@Composable
private fun encoderOptions(vm: MainViewModel, encoder: String, options: Map<String, String>, onChange: (Map<String, String>) -> Unit): EncoderOptions {
    LaunchedEffect(encoder) { vm.loadHelp(encoder) }
    val help = vm.helps.collectAsStateWithLifecycle().value[encoder]
    val error = vm.loadErrors.collectAsStateWithLifecycle().value[encoder]
    var adding by rememberSaveable(encoder) { mutableStateOf(false) }
    var editing by rememberSaveable(encoder) { mutableStateOf<String?>(null) }
    if (adding && help != null) {
        SearchDialog(
            title = stringResource(R.string.encoder_options, encoder),
            items = help.options.filter { it.name !in options },
            key = { it.name },
            matches = { o, q -> o.name.contains(q, true) || o.help.contains(q, true) },
            onDismiss = { adding = false },
            onPick = { adding = false; editing = it.name },
        ) { o ->
            Text("-${o.name}  <${o.type}>", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium)
            val sub = listOfNotNull(o.help.ifEmpty { null }, o.default?.let { stringResource(R.string.default_value, it) }).joinToString(" · ")
            if (sub.isNotEmpty()) Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    editing?.let { name ->
        val o = help?.options?.firstOrNull { it.name == name } ?: AvOption(name, "string", "", null, null, null, emptyList())
        OptionEditDialog(o, options[o.name], onDismiss = { editing = null }) { value ->
            editing = null
            onChange(options + (o.name to value))
        }
    }
    return EncoderOptions(encoder, options, help, error, onEdit = { editing = it }, onRemove = { onChange(options - it) }, onAdd = { if (help != null) adding = true else vm.loadHelp(encoder) })
}
