@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package dev.materialffmpeg.app

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.materialffmpeg.preset.AudioEncoder
import dev.materialffmpeg.preset.AudioSettings
import dev.materialffmpeg.preset.AvOption
import dev.materialffmpeg.preset.CommandBuilder
import dev.materialffmpeg.preset.Container
import dev.materialffmpeg.preset.MediaInfo
import dev.materialffmpeg.preset.OutputSettings
import dev.materialffmpeg.preset.RateMode
import dev.materialffmpeg.preset.VideoCodec
import dev.materialffmpeg.preset.VideoEncoder
import dev.materialffmpeg.preset.VideoSettings
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch

/** メイン画面: 入力の詳細 → 出力の設定 → 生成されたコマンド → 実行 */
@Composable
fun HomeScreen(
    vm: MainViewModel, input: MainViewModel.Input?, job: JobState, onPick: () -> Unit, onCommand: () -> Unit, onLicense: () -> Unit,
) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val preview by vm.preview.collectAsStateWithLifecycle()

    Scaffold(
        bottomBar = {
            if (input?.info != null && settings != null) {
                BottomBar(job, preview, onRun = vm::run, onCancel = vm::cancel)
            }
        },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("FFmpeg", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                IconButton(onClick = onCommand) { Icon(TerminalIcon, contentDescription = "コマンド") }
                Box {
                    var menu by remember { mutableStateOf(false) }
                    IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, contentDescription = "その他") }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(text = { Text("ライセンス") }, onClick = { menu = false; onLicense() })
                    }
                }
            }

            if (input == null) {
                Box(Modifier.fillMaxWidth().heightIn(min = 480.dp), contentAlignment = Alignment.Center) {
                    Button(
                        onClick = onPick,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.height(ButtonDefaults.MediumContainerHeight),
                        contentPadding = ButtonDefaults.contentPaddingFor(ButtonDefaults.MediumContainerHeight),
                    ) { Text("入力を選ぶ", style = ButtonDefaults.textStyleFor(ButtonDefaults.MediumContainerHeight)) }
                }
                return@Column
            }

            InputCard(input, removable = job !is JobState.Running, onPick = onPick, onClear = vm::clear)
            when (job) {
                is JobState.Done -> DoneCard(job, vm::dismiss)
                is JobState.Failed -> FailedCard(job, vm.log.collectAsStateWithLifecycle().value, vm::dismiss, vm::retryWithSoftware)
                else -> Unit
            }

            val info = input.info
            val s = settings
            if (info != null && s != null) {
                val enabled = job !is JobState.Running
                OutputGroup(vm, info, s, enabled)
                if (info.hasVideo && !s.container.audioOnly) VideoGroup(vm, info, s, enabled)
                if (info.hasAudio) AudioGroup(vm, s, enabled)
                RangeGroup(vm, info, s, enabled)
                preview?.let { CommandCard(it.command) { vm.editInCommand(); onCommand() } }
                Spacer(Modifier.height(8.dp))
            }
        }
    }
}

// --- 入力 ---------------------------------------------------------------------

@Composable
private fun InputCard(input: MainViewModel.Input, removable: Boolean, onPick: () -> Unit, onClear: () -> Unit) {
    Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Column(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 12.dp, bottom = 16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(input.file.name, style = MaterialTheme.typography.titleMedium, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).clickable(enabled = removable, onClick = onPick))
                if (input.probing) LoadingIndicator(Modifier.size(36.dp))
                if (removable) IconButton(onClick = onClear) { Icon(Icons.Default.Close, contentDescription = "閉じる") }
            }
            val info = input.info
            when {
                input.error != null -> Text(input.error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                info != null -> Column(Modifier.padding(end = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    StreamLine("形式", listOfNotNull(
                        info.formatName.substringBefore(','),
                        formatDuration(info.durationUs),
                        formatSize(input.file.size).takeIf { input.file.size > 0 },
                        formatBitrate(info.bitRate).ifEmpty { null },
                    ).joinToString(" · "))
                    info.video?.let { StreamLine("映像", it.detail()) }
                    info.audio.forEachIndexed { i, a -> StreamLine(if (info.audio.size > 1) "音声${i + 1}" else "音声", a.detail()) }
                    if (info.subtitleCount > 0) StreamLine("字幕", "${info.subtitleCount} 本")
                }
            }
        }
    }
}

@Composable
private fun StreamLine(label: String, value: String) {
    Row {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(44.dp).padding(top = 1.dp))
        Text(value, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
    }
}

// --- 出力の設定 ------------------------------------------------------------------

@Composable
private fun OutputGroup(vm: MainViewModel, info: MediaInfo, s: OutputSettings, enabled: Boolean) {
    Group("出力") {
        val options = Container.entries.filter { info.hasVideo || it.audioOnly || it == Container.MKV }
        ChoiceRow("コンテナ", s.container.label, options.map { it to it.label + if (it.audioOnly) " (音声のみ)" else "" }, enabled) { c ->
            vm.update { it.copy(container = c) }
        }
        TextRow("追加オプション", s.extraArgs, "-metadata title=…", enabled) { t -> vm.update { it.copy(extraArgs = t) } }
    }
}

@Composable
private fun VideoGroup(vm: MainViewModel, info: MediaInfo, s: OutputSettings, enabled: Boolean) {
    val v = info.video!!
    val hwResults by vm.hwResults.collectAsStateWithLifecycle()
    val hwTesting by vm.hwTesting.collectAsStateWithLifecycle()
    var picking by remember { mutableStateOf(false) }
    Group("映像") {
        val codecLabel = when (val video = s.video) {
            VideoSettings.Copy -> "コピー (${codecName(v.codec)})"
            VideoSettings.Disabled -> "なし"
            is VideoSettings.Encode -> video.encoder.codec.label
            is VideoSettings.Custom -> video.encoder
        }
        ChoiceRow(
            "コーデック", codecLabel,
            listOf<Pair<VideoChoice, String>>(VideoChoice.Copy to "コピー") +
                VideoCodec.entries.map { VideoChoice.Codec(it) to it.label } +
                (VideoChoice.Other to "その他のエンコーダ…") + (VideoChoice.None to "なし (-vn)"),
            enabled,
        ) { choice ->
            when (choice) {
                VideoChoice.Copy -> vm.setVideoCodec(null)
                VideoChoice.None -> vm.update { it.copy(video = VideoSettings.Disabled) }
                VideoChoice.Other -> picking = true
                is VideoChoice.Codec -> vm.setVideoCodec(choice.codec)
            }
        }
        if (picking) EncoderPickerDialog(vm, video = true, onDismiss = { picking = false }) { name ->
            picking = false
            vm.setCustomVideo(name)
        }

        when (val video = s.video) {
            is VideoSettings.Custom -> CustomVideoRows(vm, v, video, enabled) { picking = true }
            is VideoSettings.Encode -> {
                val e = video
                hwResults // 自己診断の結果で選択肢が変わる
                val hw = vm.hwFor(e.encoder.codec)
                val encoders = VideoEncoder.forCodec(e.encoder.codec).filter { !it.hardware || hw != null }
                ChoiceRow("エンコーダ", e.encoder.ffName + if (e.encoder.hardware) " (HW)" else "",
                    encoders.map { it to it.ffName + if (it.hardware) " (HW · ${hw?.name})" else "" }, enabled, vm::setVideoEncoder)
                if (hwTesting) Note("HW エンコーダを診断中… (使える組み合わせだけを残します)")
                e.preset?.let { p ->
                    ChoiceRow(if (e.encoder == VideoEncoder.LIBVPX_VP9) "cpu-used" else "preset", p, e.encoder.presets.map { it to it }, enabled) { v2 ->
                        vm.updateVideo { it.copy(preset = v2) }
                    }
                }
                val modes = if (e.encoder.hardware) e.encoder.rateModes.filter { it in hw?.modes.orEmpty() } else e.encoder.rateModes
                ChoiceRow("レート制御", e.mode.label, modes.map { it to it.label }, enabled) { m -> vm.updateVideo { it.copy(mode = m) } }
                when (e.mode) {
                    RateMode.CRF, RateMode.CQ -> NumberRow(
                        if (e.mode == RateMode.CRF) "CRF" else "品質", e.quality, "${e.encoder.qualityRange.first}–${e.encoder.qualityRange.last}", enabled,
                    ) { q -> vm.updateVideo { it.copy(quality = q.coerceIn(e.encoder.qualityRange)) } }
                    else -> NumberRow("ビットレート", e.bitrateKbps, "kbps", enabled) { b -> vm.updateVideo { it.copy(bitrateKbps = b.coerceAtLeast(1)) } }
                }
                ScaleRows(v, e.height, e.fps, enabled, { h -> vm.updateVideo { it.copy(height = h) } }) { f -> vm.updateVideo { it.copy(fps = f) } }
                val tenBit = if (e.encoder.hardware) hw?.tenBit == true else e.encoder.supports10Bit
                if (tenBit) {
                    SwitchRow(if (e.encoder.hardware) "10bit (p010le · main10)" else "10bit (yuv420p10le)", e.tenBit, enabled) { b ->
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
    ClickRow("エンコーダ", c.encoder, enabled, onPick)
    OptionalNumberRow("ビットレート (-b:v)", c.bitrateKbps, "kbps", enabled) { b -> vm.updateCustomVideo { it.copy(bitrateKbps = b) } }
    OptionalNumberRow("品質 (-q:v)", c.quality, "", enabled) { q -> vm.updateCustomVideo { it.copy(quality = q) } }
    if (help != null && help.pixFmts.isNotEmpty()) {
        ChoiceRow("pix_fmt", c.pixFmt ?: "自動", listOf<Pair<String?, String>>(null to "自動") + help.pixFmts.map { it to it }, enabled) { f ->
            vm.updateCustomVideo { it.copy(pixFmt = f) }
        }
    }
    ScaleRows(v, c.height, c.fps, enabled, { h -> vm.updateCustomVideo { it.copy(height = h) } }) { f -> vm.updateCustomVideo { it.copy(fps = f) } }
    EncoderOptions(vm, c.encoder, c.options, enabled, vm::setVideoOptions)
}

@Composable
private fun ScaleRows(v: dev.materialffmpeg.preset.VideoStream, height: Int?, fps: Double?, enabled: Boolean, onHeight: (Int?) -> Unit, onFps: (Double?) -> Unit) {
    val heights = listOf(2160, 1440, 1080, 720, 480, 360).filter { it < v.displayHeight }
    ChoiceRow("解像度", height?.let { "${CommandBuilder.outputSize(v, it).first}×$it" } ?: "元のまま (${v.displayWidth}×${v.displayHeight})",
        listOf<Pair<Int?, String>>(null to "元のまま") + heights.map { it to "${it}p" }, enabled, onHeight)
    val fpsOptions = listOf(60.0, 50.0, 30.0, 25.0, 24.0, 15.0).filter { it < v.fps - 0.01 }
    ChoiceRow("フレームレート", fps?.let { formatFps(it) } ?: "元のまま (${formatFps(v.fps)})",
        listOf<Pair<Double?, String>>(null to "元のまま") + fpsOptions.map { it to formatFps(it) }, enabled, onFps)
}

@Composable
private fun AudioGroup(vm: MainViewModel, s: OutputSettings, enabled: Boolean) {
    var picking by remember { mutableStateOf(false) }
    Group("音声") {
        val a = s.audio
        ChoiceRow(
            "コーデック",
            when (a) {
                AudioSettings.Copy -> "コピー"; AudioSettings.Disabled -> "なし"
                is AudioSettings.Encode -> a.encoder.label; is AudioSettings.Custom -> a.encoder
            },
            listOf<Pair<AudioChoice, String>>(AudioChoice.Copy to "コピー") +
                AudioEncoder.entries.map { AudioChoice.Encoder(it) to it.label } +
                (AudioChoice.Other to "その他のエンコーダ…") + (AudioChoice.None to "なし (-an)"),
            enabled,
        ) { choice ->
            when (choice) {
                AudioChoice.Copy -> vm.setAudio(AudioSettings.Copy)
                AudioChoice.None -> vm.setAudio(AudioSettings.Disabled)
                AudioChoice.Other -> picking = true
                is AudioChoice.Encoder -> vm.setAudio(AudioSettings.Encode(choice.encoder, choice.encoder.defaultKbps, (a as? AudioSettings.Encode)?.channels))
            }
        }
        if (picking) EncoderPickerDialog(vm, video = false, onDismiss = { picking = false }) { name ->
            picking = false
            vm.setAudio(AudioSettings.Custom(name, channels = (a as? AudioSettings.Encode)?.channels))
        }
        val channels = listOf<Pair<Int?, String>>(null to "元のまま", 1 to "1ch (モノラル)", 2 to "2ch (ステレオ)", 6 to "6ch (5.1)")
        when (a) {
            is AudioSettings.Encode -> {
                if (!a.encoder.lossless) {
                    ChoiceRow("ビットレート", "${a.bitrateKbps} kbps", listOf(64, 96, 128, 160, 192, 256, 320).map { it to "$it kbps" }, enabled) { b ->
                        vm.setAudio(a.copy(bitrateKbps = b))
                    }
                }
                ChoiceRow("チャンネル", a.channels?.let { "${it}ch" } ?: "元のまま", channels, enabled) { ch -> vm.setAudio(a.copy(channels = ch)) }
                EncoderOptions(vm, a.encoder.ffName, a.options, enabled, vm::setAudioOptions)
            }
            is AudioSettings.Custom -> {
                LaunchedEffect(a.encoder) { vm.loadHelp(a.encoder) }
                val help = vm.helps.collectAsStateWithLifecycle().value[a.encoder]
                ClickRow("エンコーダ", a.encoder, enabled) { picking = true }
                OptionalNumberRow("ビットレート (-b:a)", a.bitrateKbps, "kbps", enabled) { b -> vm.setAudio(a.copy(bitrateKbps = b)) }
                ChoiceRow("チャンネル", a.channels?.let { "${it}ch" } ?: "元のまま", channels, enabled) { ch -> vm.setAudio(a.copy(channels = ch)) }
                if (help != null && help.sampleRates.isNotEmpty()) {
                    ChoiceRow("サンプルレート", a.sampleRate?.let { "$it Hz" } ?: "元のまま",
                        listOf<Pair<Int?, String>>(null to "元のまま") + help.sampleRates.map { it to "$it Hz" }, enabled) { r ->
                        vm.setAudio(a.copy(sampleRate = r))
                    }
                }
                EncoderOptions(vm, a.encoder, a.options, enabled, vm::setAudioOptions)
            }
            else -> Unit
        }
    }
}

// --- エンコーダ固有のオプション (-h encoder=名前 の AVOption から作る) -------------------

@Composable
private fun EncoderOptions(vm: MainViewModel, encoder: String, options: Map<String, String>, enabled: Boolean, onChange: (Map<String, String>) -> Unit) {
    LaunchedEffect(encoder) { vm.loadHelp(encoder) }
    val help = vm.helps.collectAsStateWithLifecycle().value[encoder]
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
            IconButton(onClick = { onChange(options - k) }, enabled = enabled) { Icon(Icons.Default.Close, contentDescription = "外す", Modifier.size(18.dp)) }
        }
    }
    ClickRow("$encoder のオプション", help?.let { "${it.options.size} 個から追加" } ?: "読み込み中…", enabled && help != null) { adding = true }

    if (adding && help != null) {
        SearchDialog(
            title = "$encoder のオプション",
            items = help.options.filter { it.name !in options },
            key = { it.name },
            matches = { o, q -> o.name.contains(q, true) || o.help.contains(q, true) },
            onDismiss = { adding = false },
            onPick = { adding = false; editing = it },
        ) { o ->
            Text("-${o.name}  <${o.type}>", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium)
            val sub = listOfNotNull(o.help.ifEmpty { null }, o.default?.let { "既定 $it" }).joinToString(" · ")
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
                    listOfNotNull("<${o.type}>", o.min?.let { "${o.min} 〜 ${o.max}" }, o.default?.let { "既定 $it" }).joinToString(" · "),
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
        confirmButton = { TextButton(onClick = { onSet(text.trim()) }, enabled = text.isNotBlank()) { Text("設定") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("キャンセル") } },
    )
}

/** ffmpeg -encoders の一覧から選ぶ (HW は「コーデック」側で扱うので mediacodec は出さない) */
@Composable
private fun EncoderPickerDialog(vm: MainViewModel, video: Boolean, onDismiss: () -> Unit, onPick: (String) -> Unit) {
    LaunchedEffect(Unit) { vm.loadEncoders() }
    val all by vm.encoders.collectAsStateWithLifecycle()
    val list = all.filter { if (video) it.isVideo && !it.isHardware else it.isAudio }
    SearchDialog(
        title = if (video) "映像エンコーダ (${list.size})" else "音声エンコーダ (${list.size})",
        items = list,
        key = { it.name },
        matches = { e, q -> e.name.contains(q, true) || e.description.contains(q, true) },
        onDismiss = onDismiss,
        onPick = { onPick(it.name) },
    ) { e ->
        Text(e.name + if (e.experimental) "  (実験的)" else "", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium)
        Text(e.description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun <T> SearchDialog(
    title: String, items: List<T>, key: (T) -> String, matches: (T, String) -> Boolean,
    onDismiss: () -> Unit, onPick: (T) -> Unit, row: @Composable (T) -> Unit,
) {
    var query by remember { mutableStateOf("") }
    val shown = if (query.isBlank()) items else items.filter { matches(it, query.trim()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(query, { query = it }, singleLine = true, placeholder = { Text("検索") }, modifier = Modifier.fillMaxWidth())
                if (items.isEmpty()) Box(Modifier.fillMaxWidth().height(120.dp), contentAlignment = Alignment.Center) { LoadingIndicator() }
                LazyColumn(Modifier.heightIn(max = 420.dp)) {
                    items(shown, key = key) { item ->
                        Column(Modifier.fillMaxWidth().clickable { onPick(item) }.padding(vertical = 8.dp)) { row(item) }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("閉じる") } },
    )
}

@Composable
private fun RangeGroup(vm: MainViewModel, info: MediaInfo, s: OutputSettings, enabled: Boolean) {
    Group("範囲") {
        TimeRow("開始 (-ss)", s.startUs, "0", enabled) { t -> vm.update { it.copy(startUs = t) } }
        TimeRow("終了 (-to)", s.endUs, formatTime(info.durationUs), enabled) { t -> vm.update { it.copy(endUs = t) } }
    }
}

// --- コマンド --------------------------------------------------------------------

@Composable
private fun CommandCard(command: String, onEdit: () -> Unit) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    Group("コマンド") {
        SelectionContainer {
            Text(command, fontFamily = FontFamily.Monospace, fontSize = 12.sp, lineHeight = 16.sp,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
        }
        Row(Modifier.padding(horizontal = 8.dp)) {
            TextButton(onClick = { scope.launch { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("ffmpeg", command))) } }) { Text("コピー") }
            TextButton(onClick = onEdit) { Text("編集して実行") }
        }
    }
}

@Composable
private fun BottomBar(job: JobState, preview: MainViewModel.Preview?, onRun: () -> Unit, onCancel: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.navigationBarsPadding().padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (job is JobState.Running) {
                val f = job.fraction
                if (f != null) LinearWavyProgressIndicator(progress = { f }, modifier = Modifier.fillMaxWidth())
                else LinearWavyProgressIndicator(Modifier.fillMaxWidth())
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        buildList {
                            f?.let { add("${(it * 100).toInt()}%") }
                            if (job.speed > 0) add("%.2f×".format(job.speed))
                            job.etaSec?.let { add("残り ${formatDuration(it * 1_000_000)}") }
                            add(job.label)
                            if (job.stalled) add("停止中?")
                        }.joinToString(" · "),
                        style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace, modifier = Modifier.weight(1f),
                    )
                    OutlinedButton(onClick = onCancel, shapes = ButtonDefaults.shapes()) { Text("キャンセル") }
                }
            } else {
                preview?.problems?.forEach { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                Button(
                    onClick = onRun,
                    enabled = preview != null && preview.problems.isEmpty(),
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier.fillMaxWidth().height(ButtonDefaults.MediumContainerHeight),
                    contentPadding = ButtonDefaults.contentPaddingFor(ButtonDefaults.MediumContainerHeight),
                ) { Text("実行", style = ButtonDefaults.textStyleFor(ButtonDefaults.MediumContainerHeight)) }
            }
        }
    }
}

// --- 結果 ---------------------------------------------------------------------

@Composable
private fun DoneCard(job: JobState.Done, onDismiss: () -> Unit) {
    val context = LocalContext.current
    Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.primaryContainer) {
        Column(Modifier.fillMaxWidth().padding(start = 20.dp, end = 12.dp, top = 16.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                buildList {
                    add("完了")
                    if (job.inputSize > 0 && job.outputSize > 0) add("${formatSize(job.inputSize)} → ${formatSize(job.outputSize)} (${job.outputSize * 100 / job.inputSize}%)")
                    else if (job.outputSize > 0) add(formatSize(job.outputSize))
                    add(formatDuration(job.elapsedMs * 1000))
                }.joinToString(" · "),
                style = MaterialTheme.typography.titleSmall,
            )
            val uri = job.outputs.firstOrNull()
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (uri != null) {
                    Button(onClick = { share(context, uri, job.mime) }, shapes = ButtonDefaults.shapes()) {
                        Icon(Icons.Default.Share, null, Modifier.size(ButtonDefaults.IconSize))
                        Spacer(Modifier.size(ButtonDefaults.IconSpacing)); Text("共有")
                    }
                    FilledTonalButton(onClick = { open(context, uri, job.mime) }, shapes = ButtonDefaults.shapes()) {
                        Icon(Icons.Default.PlayArrow, null, Modifier.size(ButtonDefaults.IconSize))
                        Spacer(Modifier.size(ButtonDefaults.IconSpacing)); Text("開く")
                    }
                }
                Spacer(Modifier.weight(1f))
                IconButton(onClick = onDismiss) { Icon(Icons.Default.Close, contentDescription = "閉じる") }
            }
        }
    }
}

@Composable
private fun FailedCard(job: JobState.Failed, log: List<String>, onDismiss: () -> Unit, onRetry: () -> Unit) {
    Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.errorContainer) {
        Column(Modifier.fillMaxWidth().padding(start = 20.dp, end = 12.dp, top = 16.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(job.message, style = MaterialTheme.typography.titleSmall)
            SelectionContainer {
                Text(log.takeLast(8).joinToString("\n"), fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 14.sp)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (job.retryWithSoftware) {
                    FilledTonalButton(onClick = onRetry, shapes = ButtonDefaults.shapes()) { Text("SW エンコーダで再実行") }
                }
                Spacer(Modifier.weight(1f))
                IconButton(onClick = onDismiss) { Icon(Icons.Default.Close, contentDescription = "閉じる") }
            }
        }
    }
}

// --- 部品 ---------------------------------------------------------------------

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

/** ラベルと値の行。タップで候補のメニューを出す */
@Composable
private fun <T> ChoiceRow(label: String, value: String, options: List<Pair<T, String>>, enabled: Boolean, onSelect: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        Row(
            Modifier.fillMaxWidth().clickable(enabled = enabled) { open = true }.padding(start = 16.dp, end = 8.dp).heightIn(min = 48.dp),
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

@Composable
private fun NumberRow(label: String, value: Int, suffix: String, enabled: Boolean, onChange: (Int) -> Unit) {
    var text by remember(value) { mutableStateOf(value.toString()) }
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        OutlinedTextField(
            value = text,
            onValueChange = { t -> text = t.filter(Char::isDigit).take(6); text.toIntOrNull()?.let(onChange) },
            enabled = enabled,
            singleLine = true,
            textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
            suffix = { Text(suffix, style = MaterialTheme.typography.bodySmall) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.width(168.dp),
        )
    }
}

@Composable
private fun TimeRow(label: String, valueUs: Long?, placeholder: String, enabled: Boolean, onChange: (Long?) -> Unit) {
    var text by remember(valueUs) { mutableStateOf(valueUs?.let(::formatTime) ?: "") }
    val error = text.isNotBlank() && parseTime(text) == null
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        OutlinedTextField(
            value = text,
            onValueChange = { t -> text = t; if (t.isBlank()) onChange(null) else parseTime(t)?.let(onChange) },
            enabled = enabled,
            singleLine = true,
            isError = error,
            placeholder = { Text(placeholder, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium) },
            textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
            modifier = Modifier.width(168.dp),
        )
    }
}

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
        Modifier.fillMaxWidth().clickable(enabled = enabled, onClick = onClick).padding(horizontal = 16.dp).heightIn(min = 48.dp),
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

/** 空欄 = 指定しない */
@Composable
private fun OptionalNumberRow(label: String, value: Int?, suffix: String, enabled: Boolean, onChange: (Int?) -> Unit) {
    var text by remember(value) { mutableStateOf(value?.toString().orEmpty()) }
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        OutlinedTextField(
            value = text,
            onValueChange = { t -> text = t.filter(Char::isDigit).take(6); onChange(text.toIntOrNull()) },
            enabled = enabled,
            singleLine = true,
            placeholder = { Text("自動", style = MaterialTheme.typography.bodyMedium) },
            textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
            suffix = { if (suffix.isNotEmpty()) Text(suffix, style = MaterialTheme.typography.bodySmall) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.width(168.dp),
        )
    }
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp).heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange, enabled = enabled)
    }
}

/** メニューの選択肢: 「コピー」「なし」とコーデックを区別する */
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

private fun share(context: android.content.Context, uri: Uri, mime: String) {
    val send = Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    context.startActivity(Intent.createChooser(send, null))
}

private fun open(context: android.content.Context, uri: Uri, mime: String) {
    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) }
}
