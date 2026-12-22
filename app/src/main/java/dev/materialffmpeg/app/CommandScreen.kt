@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package dev.materialffmpeg.app

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Command mode: runs ffmpeg / ffprobe arguments as they are (the fully compatible entry point).
 * {in} = the chosen file, {out.ext} = an output (saved to Download/MaterialFFmpeg on success)
 */
@Composable
fun CommandScreen(
    command: String,
    onCommandChange: (String) -> Unit,
    input: MainViewModel.Input?,
    job: JobState,
    log: List<String>,
    onPick: () -> Unit,
    onRun: () -> Unit,
    onCancel: () -> Unit,
    onBack: () -> Unit,
) {
    BackHandler(onBack = onBack)
    val running = job is JobState.Running
    val listState = rememberLazyListState()
    LaunchedEffect(log.size) { if (log.isNotEmpty()) listState.scrollToItem(log.lastIndex) }

    Scaffold { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.back)) }
                Text(stringResource(R.string.command), style = MaterialTheme.typography.titleLarge)
            }
            OutlinedTextField(
                value = command,
                onValueChange = onCommandChange,
                modifier = Modifier.fillMaxWidth(),
                textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                minLines = 3,
                enabled = !running,
                supportingText = {
                    Text(input?.let { stringResource(R.string.command_hint_input, it.file.name) } ?: stringResource(R.string.command_hint))
                },
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (running) {
                    OutlinedButton(onClick = onCancel, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.cancel)) }
                } else {
                    Button(onClick = onRun, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.run)) }
                    TextButton(onClick = onPick) { Text(stringResource(if (input == null) R.string.choose_file else R.string.change_file)) }
                }
            }
            when (job) {
                is JobState.Running -> {
                    val f = job.fraction
                    if (f != null) LinearWavyProgressIndicator(progress = { f }, Modifier.fillMaxWidth())
                    else LinearWavyProgressIndicator(Modifier.fillMaxWidth())
                }
                // Results of jobs started elsewhere (the main screen) are not shown here
                is JobState.Done -> if (job.kind == JobKind.COMMAND) Text(
                    listOfNotNull(
                        stringResource(R.string.done),
                        formatDuration(job.elapsedMs * 1000),
                        job.outputs.size.takeIf { it > 0 }?.let { pluralStringResource(R.plurals.saved_to_downloads, it, it) },
                    ).joinToString(" · "),
                    style = MaterialTheme.typography.titleSmall,
                )
                is JobState.Failed -> if (job.kind == JobKind.COMMAND) Text(job.message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.titleSmall)
                JobState.Idle -> Unit
            }
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainer,
                shape = MaterialTheme.shapes.large,
                modifier = Modifier.fillMaxWidth().weight(1f).padding(bottom = 16.dp),
            ) {
                SelectionContainer {
                    LazyColumn(state = listState, modifier = Modifier.padding(12.dp)) {
                        items(log) { line ->
                            Text(line, fontFamily = FontFamily.Monospace, fontSize = 10.sp, lineHeight = 13.sp)
                        }
                    }
                }
            }
        }
    }
}
