@file:OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalMaterial3Api::class)

package dev.materialffmpeg.app

import android.content.ClipData
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MediumExtendedFloatingActionButton
import androidx.compose.material3.MediumFlexibleTopAppBar
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.materialffmpeg.preset.CommandBuilder
import dev.materialffmpeg.preset.MediaInfo
import dev.materialffmpeg.preset.OutputSettings
import kotlinx.coroutines.launch

/**
 * Main screen: input, jobs, settings and the command. The settings are there without an input as well, and are adapted
 * to it once it is chosen. One thing stands out at a time: the card that asks for an input, then the button that runs it
 */
@Composable
fun HomeScreen(
    vm: MainViewModel, input: MainViewModel.Input?, jobs: List<JobEntry>, onPick: () -> Unit, onRun: () -> Unit,
    onRetry: (Long) -> Unit, onCommand: () -> Unit, onLicense: () -> Unit,
) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val preview by vm.preview.collectAsStateWithLifecycle()
    val invalidFields by vm.invalidFields.collectAsStateWithLifecycle()
    val hwResults by vm.hwResults.collectAsStateWithLifecycle()
    val interrupted by vm.interrupted.collectAsStateWithLifecycle()
    val newJobs by vm.newJobs.collectAsStateWithLifecycle()
    val running = jobs.firstOrNull { it.state is JobState.Running }

    val inputAndJobs: @Composable () -> Unit = {
        if (input == null) PickCard(onPick) else InputCard(input, preview, onPick = onPick, onClear = vm::clear)
        running?.let { RunningCard(it, it.state as JobState.Running) { vm.cancel(it.id) } }
        if (interrupted) FailedCard(null, stringResource(R.string.error_interrupted), onDismiss = vm::dismissInterrupted)
        JobLists(jobs, vm, onRetry)
    }
    val known = input?.info
    val info = known ?: CommandBuilder.ANY_INPUT
    val output: @Composable () -> Unit = {
        val initial = remember(input, hwResults) { vm.initialSettings() }
        OutputGroup(vm, info, settings, changed = settings.copy(startUs = null, endUs = null) != initial)
        if (info.hasVideo && !settings.container.audioOnly) VideoGroup(vm, info, settings, known != null)
        if (info.hasAudio) AudioGroup(vm, info, settings)
    }
    val rangeAndCommand: @Composable () -> Unit = {
        if (known != null) RangeGroup(vm, known, settings)
        CommandGroup(vm, settings, preview?.command.orEmpty(), onEdit = { vm.editInCommand(); onCommand() })
        TextButton(onClick = onLicense, Modifier.padding(start = 4.dp)) { Text(stringResource(R.string.licenses)) }
    }

    val scroll = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val background = MaterialTheme.colorScheme.surfaceContainer
    var hardware by rememberSaveable { mutableStateOf(false) }
    if (hardware) HardwareSheet(vm) { hardware = false }
    Scaffold(
        modifier = Modifier.nestedScroll(scroll.nestedScrollConnection),
        containerColor = background,
        topBar = {
            MediumFlexibleTopAppBar(
                title = { Text("FFmpeg") },
                actions = {
                    IconButton(onClick = { hardware = true }) { Icon(ChipIcon, contentDescription = stringResource(R.string.hardware)) }
                    IconButton(onClick = onCommand) { Icon(TerminalIcon, contentDescription = stringResource(R.string.command)) }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = background, scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
                scrollBehavior = scroll,
            )
        },
        floatingActionButton = {
            val problems = problems(preview, invalidFields.isEmpty())
            if (problems.isNotEmpty()) ProblemCard(problems)
            // The overload with separate text and icon would leave the button without a name for screen readers
            else if (known != null && newJobs > 0) MediumExtendedFloatingActionButton(onClick = onRun, containerColor = MaterialTheme.colorScheme.primary) {
                val queued = jobs.any(JobEntry::isPending)
                Icon(if (queued) Icons.Default.Add else Icons.Default.PlayArrow, contentDescription = null, Modifier.size(28.dp))
                Spacer(Modifier.width(12.dp))
                Text(stringResource(if (queued) R.string.add_to_queue else R.string.run) + if (newJobs > 1) " ($newJobs)" else "")
            }
        },
    ) { padding ->
        BoxWithConstraints(Modifier.fillMaxSize().padding(top = padding.calculateTopPadding()).consumeWindowInsets(padding).imePadding(), contentAlignment = Alignment.TopCenter) {
            // On a wide screen the settings stay in view beside the file and the jobs
            if (maxWidth >= 840.dp) Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                Pane(Modifier.weight(1f)) { inputAndJobs(); rangeAndCommand() }
                Pane(Modifier.weight(1f)) { output() }
            } else Pane(Modifier.padding(horizontal = 16.dp).widthIn(max = 640.dp)) { inputAndJobs(); output(); rangeAndCommand() }
        }
    }
}

@Composable
private fun Pane(modifier: Modifier, content: @Composable () -> Unit) {
    Column(modifier.fillMaxHeight().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        content()
        // The last item can be scrolled above the button
        Spacer(Modifier.navigationBarsPadding().height(112.dp))
    }
}

// --- Input ---------------------------------------------------------------------

@Composable
private fun PickCard(onPick: () -> Unit) {
    Surface(onClick = onPick, shape = MaterialTheme.shapes.extraLargeIncreased, color = MaterialTheme.colorScheme.primaryContainer, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(24.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(20.dp)) {
            Box(Modifier.size(72.dp).background(MaterialTheme.colorScheme.primary, MaterialShapes.Cookie9Sided.toShape()), contentAlignment = Alignment.Center) {
                Icon(Icons.Default.Add, contentDescription = null, Modifier.size(32.dp), tint = MaterialTheme.colorScheme.onPrimary)
            }
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(R.string.choose_input), style = MaterialTheme.typography.headlineSmallEmphasized)
                Text(stringResource(R.string.choose_input_detail), style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

@Composable
private fun InputCard(input: MainViewModel.Input, preview: MainViewModel.Preview?, onPick: () -> Unit, onClear: () -> Unit) {
    val context = LocalContext.current
    Surface(shape = MaterialTheme.shapes.extraLargeIncreased, color = MaterialTheme.colorScheme.secondaryContainer) {
        Column(Modifier.fillMaxWidth().padding(start = 24.dp, end = 12.dp, top = 12.dp, bottom = 20.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(input.file.name, style = MaterialTheme.typography.titleLargeEmphasized, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).clickable(onClickLabel = stringResource(R.string.change_file), onClick = onPick).padding(vertical = 10.dp))
                if (input.probing) LoadingIndicator(Modifier.size(48.dp), color = MaterialTheme.colorScheme.onSecondaryContainer)
                IconButton(onClick = onClear) { Icon(Icons.Default.Close, contentDescription = stringResource(R.string.close)) }
            }
            if (input.more.isNotEmpty()) Text(
                pluralStringResource(R.plurals.more_files, input.more.size, input.more.size, input.more.joinToString { it.name }),
                style = MaterialTheme.typography.bodyMedium, maxLines = 3, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(end = 12.dp),
            )
            val info = input.info
            when {
                input.error != null -> Text(input.error.ifBlank { stringResource(R.string.could_not_read) }, color = MaterialTheme.colorScheme.error)
                info != null -> {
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
                    if (info.subtitles.isNotEmpty()) {
                        StreamLine(stringResource(R.string.stream_subtitles), pluralStringResource(R.plurals.subtitle_tracks, info.subtitles.size, info.subtitles.size))
                    }
                    // What the job leaves out
                    preview?.notes?.forEach { Text(context.textOf(it), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp, end = 12.dp)) }
                }
            }
        }
    }
}

@Composable
private fun StreamLine(label: String, value: String) {
    Row(Modifier.padding(end = 12.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium, modifier = Modifier.width(56.dp).padding(top = 1.dp))
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun RangeGroup(vm: MainViewModel, info: MediaInfo, s: OutputSettings) {
    Group(stringResource(R.string.group_range)) {
        item("range") { shapes ->
            SegmentedListItem(shapes = shapes) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TimeField(vm, stringResource(R.string.range_start), s.startUs, "0", Modifier.weight(1f)) { t -> vm.update { it.copy(startUs = t) } }
                    TimeField(vm, stringResource(R.string.range_end), s.endUs, formatTime(info.durationUs), Modifier.weight(1f)) { t -> vm.update { it.copy(endUs = t) } }
                }
            }
        }
    }
}

// --- Command --------------------------------------------------------------------

/** [command] is empty while no file is open */
@Composable
private fun CommandGroup(vm: MainViewModel, s: OutputSettings, command: String, onEdit: () -> Unit) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    Group(stringResource(R.string.group_command)) {
        item("extra") { shapes ->
            SegmentedListItem(shapes = shapes) {
                TextField(
                    value = s.extraArgs, onValueChange = { t -> vm.update { it.copy(extraArgs = t) } }, modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.extra_options)) }, placeholder = { Text("-metadata title=…") },
                    textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                )
            }
        }
        if (command.isNotEmpty()) item("command") { shapes ->
            SegmentedListItem(shapes = shapes) {
                Column {
                    SelectionContainer { CodeText(command) }
                    Row {
                        TextButton(onClick = { scope.launch { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("ffmpeg", command))) } }) { Text(stringResource(R.string.copy)) }
                        TextButton(onClick = onEdit) { Text(stringResource(R.string.edit_and_run)) }
                    }
                }
            }
        }
    }
}

// --- Running --------------------------------------------------------------------

/** What keeps the job from running */
@Composable
private fun problems(preview: MainViewModel.Preview?, fieldsValid: Boolean): List<String> {
    val context = LocalContext.current
    return listOfNotNull(stringResource(R.string.problem_invalid_field).takeIf { !fieldsValid }) + preview?.problems.orEmpty().map { context.textOf(it) } +
        listOfNotNull(preview?.extraOptionsError?.let { stringResource(R.string.problem_extra_options, unterminatedText(it)) })
}

/** Takes the place of the button */
@Composable
private fun ProblemCard(problems: List<String>) {
    Surface(color = MaterialTheme.colorScheme.errorContainer, shape = MaterialTheme.shapes.large, shadowElevation = 3.dp,
        // It takes the place of the button, which has to be heard as well
        modifier = Modifier.padding(start = 32.dp).widthIn(max = 480.dp).semantics { liveRegion = LiveRegionMode.Polite }) {
        Column(Modifier.padding(horizontal = 20.dp, vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            problems.forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
        }
    }
}

@Composable
internal fun unterminatedText(e: dev.materialffmpeg.command.CommandLine.ParseException): String =
    stringResource(R.string.unterminated_quote, e.quote.toString())
