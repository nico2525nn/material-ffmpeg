@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package dev.materialffmpeg.app

import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.ListItemShapes
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.OutlinedButton
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.materialffmpeg.preset.VideoSettings

/** The running job, with its progress in large */
@Composable
fun RunningCard(entry: JobEntry, job: JobState.Running, onCancel: () -> Unit) {
    val f = job.fraction
    Surface(color = MaterialTheme.colorScheme.primaryContainer, shape = MaterialTheme.shapes.extraLargeIncreased) {
        Column(Modifier.fillMaxWidth().padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            entry.request.input?.let { Text(it.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    if (f != null) Text("${(f * 100).toInt()}%", style = MaterialTheme.typography.displayMediumEmphasized)
                    val left = job.etaSec?.let { stringResource(R.string.time_left, formatDuration(it * 1_000_000)) }
                    val label = job.label ?: stringResource(if (job.saving) R.string.saving else R.string.preparing)
                    val stalled = stringResource(R.string.stalled)
                    Text(listOfNotNull(
                        "%.2f×".format(job.speed).takeIf { job.speed > 0 }, left, label.takeIf { job.pipeline == null || job.saving }, stalled.takeIf { job.stalled },
                    ).joinToString(" · "), style = MaterialTheme.typography.bodyLarge)
                }
                FilledTonalButton(onClick = onCancel, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.cancel)) }
            }
            if (f != null) LinearWavyProgressIndicator(progress = { f }, modifier = Modifier.fillMaxWidth())
            else LinearWavyProgressIndicator(Modifier.fillMaxWidth())
            job.pipeline?.let { PipelineBadges(it) }
        }
    }
}

@Composable
fun JobLists(jobs: List<JobEntry>, vm: MainViewModel, onRetry: (Long) -> Unit) {
    val waiting = jobs.filter { it.state == JobState.Waiting }
    val finished = jobs.filter { !it.isPending }.asReversed() // the latest first
    JobGroup(stringResource(R.string.waiting_n, waiting.size), waiting, clearAll(R.string.remove_all, waiting, vm::removeWaiting)) { shapes, entry ->
        SegmentedListItem(
            shapes = shapes, supportingContent = { ValueText(summary(entry.request), maxLines = 2) },
            trailingContent = { CloseButton(R.string.remove) { vm.remove(entry.id) } },
        ) { ValueText(entry.request.input?.name ?: stringResource(R.string.command)) }
    }
    JobGroup(stringResource(R.string.group_finished), finished, clearAll(R.string.clear_list, finished, vm::removeFinished)) { shapes, entry ->
        when (val state = entry.state) {
            is JobState.Done -> DoneItem(shapes, entry, state) { vm.remove(entry.id) }
            is JobState.Failed -> FailedCard(entry.request.input?.name, state.message, state.log, { onRetry(entry.id) }.takeIf { state.softwareRetry != null }, shapes.shape) { vm.remove(entry.id) }
            else -> Unit
        }
    }
}

/** The first few, and the rest on request: there can be hundreds, and the settings are below */
@Composable
private fun JobGroup(title: String, jobs: List<JobEntry>, action: (@Composable () -> Unit)?, row: @Composable (ListItemShapes, JobEntry) -> Unit) {
    var all by rememberSaveable { mutableStateOf(false) }
    if (jobs.isEmpty()) return
    val shown = if (all || jobs.size <= SHORT_LIST + 1) jobs else jobs.take(SHORT_LIST)
    Group(title, action) {
        shown.forEach { entry -> item(entry.id) { shapes -> row(shapes, entry) } }
        if (shown.size < jobs.size) item("all") { shapes -> SegmentedListItem(onClick = { all = true }, shapes = shapes) { Text(stringResource(R.string.show_all, jobs.size)) } }
    }
}

private const val SHORT_LIST = 5

private fun clearAll(@StringRes label: Int, jobs: List<JobEntry>, onClick: () -> Unit): (@Composable () -> Unit)? =
    if (jobs.size < 2) null else { { TextButton(onClick = onClick) { Text(stringResource(label)) } } }

private fun summary(request: JobRequest): String = when (request) {
    is SettingsJob -> when (val v = request.settings.video) {
        is VideoSettings.Encode -> v.encoder.ffName
        is VideoSettings.Custom -> v.encoder
        VideoSettings.Copy -> "copy"
        VideoSettings.Disabled -> "-vn"
    } + " · " + request.settings.container.label
    is CommandJob -> request.command
}

@Composable
private fun CloseButton(@StringRes description: Int = R.string.close, onClick: () -> Unit) =
    IconButton(onClick = onClick) { Icon(Icons.Default.Close, contentDescription = stringResource(description)) }

@Composable
private fun DoneItem(shapes: ListItemShapes, entry: JobEntry, job: JobState.Done, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val single = job.outputs.singleOrNull()
    val detail = listOfNotNull(
        if (job.outputs.size > 1) pluralStringResource(R.plurals.saved_to_downloads, job.outputs.size, job.outputs.size) else null,
        when {
            job.outputSize <= 0 -> null
            job.inputSize > 0 -> "${formatSize(job.inputSize)} → ${formatSize(job.outputSize)} (${job.outputSize * 100 / job.inputSize}%)"
            else -> formatSize(job.outputSize)
        },
        formatDuration(job.elapsedMs * 1000),
    ).joinToString(" · ")
    val supporting: @Composable () -> Unit = {
        Column {
            Text(detail)
            job.pipeline?.let { PipelineBadges(it, Modifier.padding(top = 8.dp)) }
        }
    }
    val buttons: @Composable () -> Unit = {
        Row {
            if (job.outputs.isNotEmpty() && !job.isSet) IconButton(onClick = { share(context, job.outputs, job.mime) }) {
                Icon(Icons.Default.Share, contentDescription = stringResource(R.string.share))
            }
            CloseButton(onClick = onDismiss)
        }
    }
    val name: @Composable () -> Unit = { ValueText(entry.request.input?.name ?: stringResource(R.string.command)) }
    if (single == null) SegmentedListItem(shapes = shapes, supportingContent = supporting, trailingContent = buttons, content = name)
    else SegmentedListItem(onClick = { open(context, single, job.mime) }, shapes = shapes, supportingContent = supporting, trailingContent = buttons, content = name)
}

@Composable
fun FailedCard(name: String?, message: String, log: List<String> = emptyList(), onRetry: (() -> Unit)? = null, shape: Shape = MaterialTheme.shapes.large, onDismiss: () -> Unit) {
    var showLog by rememberSaveable { mutableStateOf(false) }
    Surface(color = MaterialTheme.colorScheme.errorContainer, shape = shape) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 8.dp)) {
            Column(Modifier.weight(1f).padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (name != null) Text(name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(message, style = MaterialTheme.typography.titleSmall)
                if (showLog) SelectionContainer {
                    Text(log.joinToString("\n"), fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 14.sp)
                }
                if (onRetry != null || log.isNotEmpty()) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (onRetry != null) FilledTonalButton(onClick = onRetry, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.retry_software)) }
                    // Most of it repeats the message, so it opens on request
                    if (log.isNotEmpty()) OutlinedButton(
                        onClick = { showLog = !showLog }, shapes = ButtonDefaults.shapes(),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = LocalContentColor.current),
                        border = BorderStroke(1.dp, LocalContentColor.current),
                    ) { Text(stringResource(if (showLog) R.string.hide_log else R.string.show_log)) }
                }
            }
            CloseButton(onClick = onDismiss)
        }
    }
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
